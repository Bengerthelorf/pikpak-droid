package com.snaix.pikpak.library

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatSpinner
import com.google.android.material.R as MaterialResources
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.SettingsSection
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.cloudInstant
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.drive.*
import com.snaix.pikpak.drive.preview.PreviewFile
import com.snaix.pikpak.library.metadata.ActorPortraits
import com.snaix.pikpak.library.metadata.AdultPoster
import com.snaix.pikpak.library.metadata.LibraryMetadataProvider
import com.snaix.pikpak.library.metatube.MetaTubeLibraryActions
import com.snaix.pikpak.library.metatube.SourceCatalog
import com.snaix.pikpak.library.metatube.MetaTubeMatch
import com.snaix.pikpak.library.theporndb.ThePornDbMatch
import com.snaix.pikpak.library.tmdb.*
import com.snaix.pikpak.library.ui.*
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.player.WatchRecord
import com.snaix.pikpak.player.elapsedPlaybackTime
import com.snaix.pikpak.player.watchProgress
import com.snaix.pikpak.settings.AppLanguages
import com.snaix.pikpak.settingsIntent
import com.snaix.pikpak.transfer.allows
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.*
import java.text.Collator
import java.util.Locale

internal class MediaLibraryActions(
    private val context: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
    private val openPlayback: (CloudFile, WatchRecord?, () -> Boolean) -> Unit,
) {
    private fun play(file: CloudFile) = openPlayback(file, null) { true }
    private val tmdb = TmdbLibraryActions(context, model, actions)
    val metaTube = MetaTubeLibraryActions(context, model, actions)

    fun correctTmdbMatch() = tmdb.correctMatch()
    fun changeTmdbArtwork() = tmdb.changeArtwork()
    fun canChangeTmdbArtwork(): Boolean {
        val data = model.library ?: return false
        val work = model.location.libraryFileId?.let(data::workContaining) ?: return false
        return model.tmdbCatalog.hasToken() && data.tmdbIdentity(work) != null
    }

    fun rows(data: LibraryPresentation?, filter: Pair<LibraryCategory, MediaLabel?>,
        loading: Boolean, error: String?, thumbnails: Boolean, randomSeed: Long?, term: String,
        browse: LibraryBrowsePage?, sort: Pair<LibraryBrowseSort, Boolean>, nsfwExpanded: Boolean,
        nsfwInWatching: Boolean, nsfwFilter: LibraryNsfwFilter,
        nsfwOrganization: LibraryBrowsePresentation?, scanningFiles: Boolean,
        indexSections: (List<LibraryBrowseSection>) -> Unit = {},
        limit: Int = Int.MAX_VALUE, more: () -> Unit = {}): List<WorkspaceRow> = buildList {
        if (data == null) {
            if (error == null && (loading || scanningFiles)) {
                addAll(loadingRows(browse))
                return@buildList
            }
            add(WorkspaceRow(text(when {
                error != null || model.signedIn -> R.string.library_unavailable
                else -> R.string.library_account_unavailable
            }), icon = Symbol.Movie, action = if (error != null || model.signedIn) actions::refresh else null))
            return@buildList
        }
        if (data.sources.isEmpty()) {
            add(WorkspaceRow(text(R.string.library_no_folders), text(R.string.library_intro), Symbol.Folder,
                emptyAction = text(R.string.library_add), action = ::add))
            return@buildList
        }
        val excluded = model.excludedCategories
        val (category, color) = filter
        val selection = data.collections
        val covered = data.sources.count { it.files != null && it.folder.id !in data.incompleteSourceIds }
        if (error != null || !scanningFiles && (data.incomplete || covered < data.sources.size)) {
            val description = if (loading && covered == 0) text(R.string.library_loading)
                else text(R.string.library_directory_cache_incomplete)
            add(WorkspaceRow(text(R.string.library_collection_coverage, covered, data.sources.size), description,
                Symbol.Info, action = ::openDirectoryCache))
        }
        if (browse == null && randomSeed != null) add(WorkspaceRow(text(R.string.library_random), icon = Symbol.Video, action = ::randomOptions))
        if (browse == null && (category != LibraryCategory.All || color != null || selection.selected != LibraryCollection.All)) {
            val description = listOfNotNull(
                category.takeUnless { it == LibraryCategory.All }?.let { text(it.label) },
                color?.let { text(it.label) },
                selection.selected.takeUnless { it == LibraryCollection.All }?.let { presetTitle(it, selection) },
            ).joinToString(" · ")
            add(WorkspaceRow(text(R.string.library_filter), description, Symbol.ViewOptions, action = ::filters))
        }
        val related = browse.isNsfwBrowse && model.location.parent?.libraryFileId != null
        if (!related && term.isNotBlank()) add(WorkspaceRow(text(R.string.library_search), term, Symbol.Search,
            action = ::searchWall))
        val home = browse == null && randomSeed == null && selection.selected == LibraryCollection.All &&
            category == LibraryCategory.All && color == null && term.isBlank()
        val includesNsfw = home || browse.isNsfwBrowse || browse == LibraryBrowsePage.Watching && nsfwInWatching ||
            browse == null && selectsNsfw(data, category)
        val showTmdbImages = model.tmdbCatalog.hasToken()
        // Indexed category and genre routes already have their own membership.
        val works by lazy(LazyThreadSafetyMode.NONE) {
            val found = if (browse == null) matchingWorks(data, category, color, term, randomSeed)
                else matchingWorks(data, LibraryCategory.All, null, term)
            if (includesNsfw) found else found.filter { data.categoryOf(it) != LibraryCategory.Nsfw }
        }
        fun poster(work: LibraryWork) = (data.artwork(work).poster?.path ?: data.tmdbMatch(work)?.poster)
            ?.takeIf { showTmdbImages }?.let { TmdbPoster(data.owner, it, model.tmdbClient) }
        fun adultPoster(work: LibraryWork): AdultPoster? = data.metaTubePoster(work) ?: data.thePornDbPoster(work)
        fun hideRawArtwork(work: LibraryWork) = data.isNsfw(work) && data.categoryOf(work) != LibraryCategory.Nsfw
        fun thumbnail(work: LibraryWork, id: String? = null) = if (thumbnails && !hideRawArtwork(work)) {
            work.media.firstNotNullOfOrNull { version ->
                version.file.takeIf { it.thumbnail != null && (id == null || it.id == id) }
                    ?.let { PreviewFile(it, canRefreshLink = false) }
            }
        } else null
        fun detail(work: LibraryWork) = listOfNotNull(
            data.adultMetadata(work)?.release?.takeIf(String::isNotBlank)?.take(4)
                ?: (data.tmdbMatch(work)?.year ?: work.year)?.toString(),
            progress(work.media, data)?.takeUnless { it == text(R.string.library_watch_unknown) }).joinToString(" · ")
        val foldersWithNsfw by lazy {
            data.works.asSequence().filter(data::isNsfw).flatMap { it.media.asSequence() }
                .mapNotNull { it.file.parentId }.toSet()
        }
        fun tile(work: LibraryWork): WorkspaceRow {
            val label = color ?: work.media.firstNotNullOfOrNull { data.annotations[it.file.id]?.label }
            val video = work.media.first().file
            val coverId = video.parentId?.takeIf { id ->
                thumbnails && !hideRawArtwork(work) && (data.isNsfw(work) || id !in foldersWithNsfw)
            }
            val cover = coverId?.let { model.folderCover(CloudFile(it, work.title, true)) }
                ?.takeIf { it.selection.isNotEmpty() }
            val summary = listOfNotNull(detail(work).takeIf(String::isNotBlank), label?.let { text(it.label) }).joinToString(" · ")
            return WorkspaceRow(data.displayTitle(work), summary, Symbol.Movie, fileId = video.id,
                thumbnail = if (cover == null) thumbnail(work) else null,
                tile = DriveTile(cover != null, cover, model.coverRevision, poster = true, label = label,
                    tmdbPoster = poster(work), adultPoster = adultPoster(work)),
                action = { if (randomSeed == null || browse != null) show(work, data) else preview(video, data.owner) })
        }
        if (home || browse == LibraryBrowsePage.Watching) {
            val candidates = if (home) {
                data.history.keys.asSequence().mapNotNull(data::workContaining)
                    .distinctBy { it.media.first().file.id }
            } else works.asSequence()
            val watching = candidates.filter { (nsfwInWatching || !data.isNsfw(it)) && (excluded.isEmpty() || data.categoryOf(it) !in excluded) }
                .mapNotNull { work -> data.resumeFor(work.media)?.let { work to it } }
                .sortedWith(compareByDescending<Pair<LibraryWork, WatchRecord>> { it.second.updatedAt?.cloudInstant() }
                    .thenByDescending { it.second.fileId == data.currentQueueFile })
                .toList()
            fun options(work: LibraryWork, record: WatchRecord) {
                val file = work.media.firstOrNull { it.file.id == record.fileId }?.file ?: return
                val access = model.playbackAccess()?.takeIf { it.owner == data.owner } ?: return
                val route = model.location
                fun active() = model.playbackAccess() == access && model.location === route
                actions.choices(data.displayTitle(work), listOf(
                    Choice(text(R.string.watch_restart), Symbol.Play) { if (active()) actions.restartVideo(file, ::active) },
                    Choice(text(R.string.watch_done_here), Symbol.Movie) { if (active()) model.dismissWatching(data.owner, record, true) },
                    Choice(text(R.string.watch_hide), Symbol.Clock) { if (active()) model.dismissWatching(data.owner, record, false) },
                ))
            }
            if (browse == LibraryBrowsePage.Watching) {
                addAll(watching.map { (work, record) ->
                    WorkspaceRow(data.displayTitle(work), text(R.string.library_resume_at, elapsedPlaybackTime(record.resumeMs)),
                        Symbol.Play, fileId = record.fileId, thumbnail = thumbnail(work, record.fileId),
                        onLongClick = { options(work, record) },
                        action = { show(work, data) })
                })
                if (watching.isEmpty() && !scanningFiles) add(WorkspaceRow(text(R.string.library_collection_empty), icon = Symbol.Empty))
                return@buildList
            }
            if (watching.isNotEmpty()) {
                val visible = watching.take(8)
                val byId = visible.associate { (work, record) -> record.fileId to work }
                val title = text(R.string.library_recently_watched)
                val cards = visible.map { (work, record) ->
                    val match = data.tmdbMatch(work)
                    val art = match?.backdrop?.takeIf { showTmdbImages }
                        ?.let { TmdbPoster(data.owner, it, model.tmdbClient, TmdbArt.Backdrop) } ?: poster(work)
                    val checkpoint = text(R.string.library_resume_at, elapsedPlaybackTime(record.resumeMs))
                    val progress = record.durationMs?.takeIf { it > record.resumeMs }
                        ?.let { libraryProgressValue(record.resumeMs, it) }
                    LibraryEpisodeCard(record.fileId, data.displayTitle(work), checkpoint, art, thumbnail(work, record.fileId),
                        progress, checkpoint, listOf(data.displayTitle(work), checkpoint).joinToString(", "),
                        adultPoster = adultPoster(work))
                }
                add(WorkspaceRow(title, libraryShelf = LibraryEpisodeShelf(
                    key = "${data.owner}:watching", cards = cards, open = { id -> byId[id]?.let { show(it, data) } },
                    options = { id -> visible.firstOrNull { it.second.fileId == id }?.let { options(it.first, it.second) } },
                    all = { model.openLibraryBrowse(LibraryBrowsePage.Watching) }, title = title,
                    allLabel = R.string.library_browse_all,
                )))
            }
        }
        if (home || browse == LibraryBrowsePage.Genres) {
            val indexed = data.shelves.takeIf { excluded.isEmpty() && term.isBlank() && selection.selected == LibraryCollection.All }
            val genres = indexed?.genres ?: works.asSequence().filterNot(data::isNsfw).flatMap { work ->
                data.genres(work).distinct().asSequence().map { genre -> genre to work }
            }.groupBy({ it.first }, { it.second })
            val represented = mutableSetOf<String>()
            val cards = genres.entries.sortedWith(compareByDescending<Map.Entry<String, List<LibraryWork>>> { it.value.size }
                .thenBy { it.key }).let { entries ->
                if (home) entries.take(8) else entries
            }.map { (name, members) ->
                val posters = members.asSequence().mapNotNull(::poster).distinctBy(TmdbPoster::path).toList()
                val cover = posters.firstOrNull { represented.add(it.path) } ?: posters.firstOrNull()
                val second = posters.firstOrNull { it.path != cover?.path }
                LibraryGenreCard(name, countTitles(members.size), listOfNotNull(cover, second))
            }
            if (browse == LibraryBrowsePage.Genres) {
                val collation = Collator.getInstance(AppLanguages.locale)
                addAll(cards.sortedWith { first, second -> collation.compare(first.name, second.name) }.map { card ->
                    WorkspaceRow(card.name, libraryGenre = card,
                        action = { model.openLibraryBrowse(LibraryBrowsePage.Genre(card.name)) })
                })
                if (cards.isEmpty()) {
                    if (loading || scanningFiles) addAll(loadingRows(browse))
                    else add(WorkspaceRow(text(R.string.library_collection_empty), icon = Symbol.Empty))
                }
                return@buildList
            }
            if (cards.isNotEmpty()) {
                val title = text(R.string.library_genres)
                val railCards = cards.map { card ->
                    LibraryEpisodeCard(card.name, card.name, card.count, null, null, null, null, genre = card)
                }
                add(WorkspaceRow(title, libraryShelf = LibraryEpisodeShelf(
                    key = "${data.owner}:genres", cards = railCards, layout = LibraryShelfLayout.Genre, title = title,
                    open = { model.openLibraryBrowse(LibraryBrowsePage.Genre(it)) },
                    all = { model.openLibraryBrowse(LibraryBrowsePage.Genres) }, allLabel = R.string.library_browse_all,
                )))
            }
        }
        if (home) {
            val categories = data.shelves?.categories ?: works.groupBy(data::categoryOf)
            for (kind in LibraryCategory.shelves) {
                if (kind in excluded) continue
                val section = categories[kind] ?: continue
                val collapsible = kind == LibraryCategory.Nsfw
                val expanded = !collapsible || nsfwExpanded
                val route = LibraryBrowsePage.Category(kind)
                val visible = if (expanded) (if (data.shelves != null) section else data.sortedWorks(section, LibraryBrowseSort.Added to true)).take(12) else emptyList()
                val byId = visible.associateBy { it.media.first().file.id }
                val cards = visible.map { work ->
                    val title = data.displayTitle(work)
                    val summary = detail(work)
                    LibraryEpisodeCard(work.media.first().file.id, title, summary, poster(work), thumbnail(work), null, null,
                        listOf(title, summary).filter(String::isNotBlank).joinToString(", "),
                        adultPoster = adultPoster(work))
                }
                add(WorkspaceRow(route.title, libraryShelf = LibraryEpisodeShelf(
                    key = "${data.owner}:category:${kind.name}", cards = cards, layout = LibraryShelfLayout.BrowsePoster,
                    title = route.title, open = { id -> byId[id]?.let { show(it, data) } },
                    all = { model.openLibraryBrowse(route) }, allLabel = R.string.library_browse_all,
                    expanded = expanded, toggle = if (collapsible) ({
                        if (model.page == Page.Library && model.playbackAccess()?.owner == data.owner &&
                            model.location.libraryFileId == null && model.location.libraryBrowse == null &&
                            context.appPrivacy?.state?.value?.locked != true) {
                            model.libraryNsfwExpanded = !model.libraryNsfwExpanded
                        }
                    }) else null,
                )))
            }
        } else {
            val index = data.shelves.takeIf { related || ((excluded.isEmpty() || browse is LibraryBrowsePage.Category) &&
                term.isBlank() && selection.selected == LibraryCollection.All) }
            val filtered = when (browse) {
                is LibraryBrowsePage.Category -> index?.let { shelves ->
                    val categoryWorks = shelves.categories[browse.value].orEmpty()
                    if (!browse.isNsfwBrowse) categoryWorks else categoryWorks.filter { item ->
                        val id = item.media.first().file.id
                        nsfwFilter.matches(
                            { id in shelves.actors[it.lowercase()].orEmpty() },
                            { id in shelves.tags[it.lowercase()].orEmpty() },
                        )
                    }
                } ?: (if (related) data.works else works).filter { work ->
                    data.categoryOf(work) == browse.value && (!browse.isNsfwBrowse || nsfwFilter.matches(data.nsfwMetadata(work)))
                }
                is LibraryBrowsePage.Genre -> index?.genres?.get(browse.title) ?: works.filter { !data.isNsfw(it) && browse.title in data.genres(it) }
                else -> works
            }
            val showingMatches = browse.isNsfwBrowse && nsfwFilter.active
            if (showingMatches) {
                val count = countTitles(filtered.size)
                nsfwFilter.actor?.let { name ->
                    add(WorkspaceRow(name, count.takeIf { nsfwFilter.tags.isEmpty() }, section = true,
                        action = ::filterNsfwActors))
                }
                if (nsfwFilter.tags.isNotEmpty()) {
                    val tags = nsfwFilter.tags.joinToString(if (nsfwFilter.requireAll) " ∩ " else " ∪ ")
                    add(WorkspaceRow(tags, count, section = true, action = ::filterNsfwTags))
                }
            }
            if (filtered.size > limit) more()
            // Named groups expand each work into every matching cast or tag bucket.
            // A filtered result is a single collection. Keep the saved grouping for browsing.
            val order = nsfwOrganization?.let { it.sort to it.descending } ?: sort
            val grouped = nsfwOrganization?.takeIf { !showingMatches && it.grouping != LibraryBrowseGrouping.None }
            val byTitle = browse != null && grouped == null && order.first == LibraryBrowseSort.Title
            if (grouped != null || byTitle) {
                var remaining = limit
                val sections = if (grouped != null) data.browseSections(filtered, grouped)
                    else data.titleSections(filtered, order.second)
                if (byTitle || grouped?.grouping == LibraryBrowseGrouping.Actor || grouped?.grouping == LibraryBrowseGrouping.Tag)
                    indexSections(sections)
                if (sections.sumOf { it.works.size } > limit) more()
                for (section in sections) {
                    if (remaining == 0) break
                    section.label?.let {
                        add(WorkspaceRow(it, countTitles(section.works.size), section = true, groupKey = section.key))
                    }
                    section.works.take(remaining).forEach { add(tile(it).copy(groupKey = section.key)) }
                    remaining = (remaining - section.works.size).coerceAtLeast(0)
                }
            } else {
                addAll((if (browse == null) filtered else data.sortedWorks(filtered, order)).take(limit).map(::tile))
            }
            if (browse != null) {
                if (filtered.isEmpty()) {
                    if (loading || scanningFiles) addAll(loadingRows(browse))
                    else add(WorkspaceRow(text(R.string.library_collection_empty), icon = Symbol.Empty))
                }
                return@buildList
            }
        }
        if (home) model.saveHomePage(data, mapNotNull { it.libraryShelf })
        if (works.isEmpty() && (loading || scanningFiles)) addAll(loadingRows(browse))
        else if (works.isEmpty()) {
            val filtered = category != LibraryCategory.All || color != null || term.isNotBlank() ||
                selection.selected != LibraryCollection.All || randomSeed != null
            add(WorkspaceRow(text(if (selection.selected == LibraryCollection.All) R.string.library_empty
                else R.string.library_collection_empty), icon = if (filtered) Symbol.Search else Symbol.Empty))
            if (filtered) {
                add(WorkspaceRow(text(R.string.library_show_all_works), icon = Symbol.Refresh, action = {
                    if (model.page == Page.Library && model.location.libraryFileId == null &&
                        model.playbackAccess()?.owner == data.owner) {
                        model.libraryCategory = LibraryCategory.All
                        model.libraryLabel = null
                        model.libraryTerm = ""
                        if (randomSeed != null) model.shuffleLibrary(false)
                        if (selection.selected != LibraryCollection.All) model.selectLibraryCollection(LibraryCollection.All)
                    }
                }))
            }
        }
    }

    private fun loadingRows(browse: LibraryBrowsePage?): List<WorkspaceRow> {
        fun genre(index: Int) = LibraryGenreCard("$index", "", emptyList(), loading = true)
        if (browse == LibraryBrowsePage.Genres) {
            return List(8) { index -> WorkspaceRow("", libraryGenre = genre(index)) }
        }
        val owner = model.playbackAccess()?.owner.orEmpty()
        fun shelf(key: String, title: String, layout: LibraryShelfLayout): WorkspaceRow {
            val cards = List(4) { index ->
                LibraryEpisodeCard("loading-$index", "", "", null, null, null, null,
                    genre = if (layout == LibraryShelfLayout.Genre) genre(index) else null, loading = true)
            }
            return WorkspaceRow(title, libraryShelf = LibraryEpisodeShelf(key, cards, open = {}, title = title, layout = layout))
        }
        return if (browse == null) listOf(
            shelf("$owner:genres", text(R.string.library_genres), LibraryShelfLayout.Genre),
            shelf("$owner:category:${LibraryCategory.Films.name}", text(LibraryCategory.Films.label), LibraryShelfLayout.BrowsePoster),
            shelf("$owner:category:${LibraryCategory.Series.name}", text(LibraryCategory.Series.label), LibraryShelfLayout.BrowsePoster),
        ) else listOf(shelf("$owner:loading", text(R.string.library_loading), LibraryShelfLayout.BrowsePoster))
    }

    private fun countTitles(count: Int) =
        context.resources.getQuantityString(R.plurals.library_source_video_count, count, count)

    fun sortBrowse() {
        val route = model.location
        val access = model.playbackAccess() ?: return
        fun current() = model.location === route && model.playbackAccess() == access &&
            context.appPrivacy?.state?.value?.locked != true
        val nsfw = route.libraryBrowse.isNsfwBrowse
        val options = if (nsfw) model.libraryNsfwOrganization else LibraryBrowsePresentation(
            sort = model.libraryBrowseSort, descending = model.libraryBrowseDescending,
        )
        actions.libraryOrganizationOptions(options, nsfw, allowGrouping = nsfw && !model.libraryNsfwFilter.active) {
            if (current()) {
                if (nsfw) model.applyLibraryNsfwOrganization(it)
                else {
                    model.libraryBrowseSort = it.sort
                    model.libraryBrowseDescending = it.descending
                }
            }
        }
    }

    fun changeCategory() {
        val route = model.location
        val access = model.playbackAccess() ?: return
        val data = model.library ?: return
        val work = data.workContaining(route.libraryFileId ?: return) ?: return
        val identity = data.tmdbIdentity(work) ?: return
        val selected = data.categoryOverrides[identity.key]
        val automatic = data.automaticCategory(work, identity)
        fun choose(category: LibraryCategory?) {
            if (selected != category && currentDetail(access, route)) model.changeLibraryCategory(access, identity, category)
        }
        actions.choices(text(R.string.library_change_category), buildList {
            add(Choice(text(R.string.ui_automatic), Symbol.ViewOptions, text(automatic.label), selected = selected == null) { choose(null) })
            LibraryCategory.publicShelves.forEach { category ->
                add(Choice(text(category.label), category.filterSymbol, selected = selected == category) { choose(category) })
            }
        })
    }

    fun editLocal() {
        val route = model.location
        val access = model.playbackAccess() ?: return
        val work = model.library?.workContaining(route.libraryFileId ?: return) ?: return
        editLocalDescription(context, actions, work) { changes ->
            if (model.location === route && model.playbackAccess() == access && context.appPrivacy?.state?.value?.locked != true)
                model.saveScreenChanges(access, changes) { com.snaix.pikpak.WorkspaceWidget.refresh(context) }
        }
    }

    fun filterNsfwActors() = filterNsfw(true)
    fun filterNsfwTags() = filterNsfw(false)

    private fun filterNsfw(actors: Boolean) {
        val route = model.location.takeIf { it.libraryBrowse.isNsfwBrowse && it.libraryFileId == null } ?: return
        val access = model.playbackAccess() ?: return
        val data = model.library?.takeIf { it.owner == access.owner } ?: return
        val filter = model.libraryNsfwFilter
        val labels = mutableMapOf<String, String>()
        val portraits = if (actors) ActorPortraits(context, data) else null
        val counts = data.works.asSequence().filter { data.categoryOf(it) == LibraryCategory.Nsfw }
            .mapNotNull(data::nsfwMetadata).flatMap { metadata ->
                portraits?.include(metadata)
                (if (actors) metadata.cast else metadata.genres).map(String::trim).filter(String::isNotEmpty)
                    .distinctBy { it.lowercase() }
            }.groupingBy { name -> labels.getOrPut(name.lowercase()) { name } }.eachCount()
        showFacetPicker(context, actions, actors, counts, filter, portraits) {
            if (model.location === route && model.playbackAccess() == access &&
                context.appPrivacy?.state?.value?.locked != true) model.libraryNsfwFilter = it
        }
    }

    private fun matchingWorks(data: LibraryPresentation, category: LibraryCategory, color: MediaLabel?, term: String,
        randomSeed: Long? = null): List<LibraryWork> {
        val query = screenTitleKey(term)
        val found = data.collectionWorks(category,color,randomSeed = randomSeed)
        val excluded = model.excludedCategories
        val results = if (excluded.isEmpty()) found else found.filter { data.categoryOf(it) !in excluded }
        if (query.isEmpty()) return results
        val hits = data.shelves?.search?.takeIf { it.first == query }?.second
        return results.filter { work ->
            if (hits != null) return@filter data.workContaining(work.media.first().file.id)?.media?.first()?.file?.id in hits
            screenTitleKey(data.displayTitle(work)).contains(query) ||
                screenTitleKey(work.title).contains(query)
        }
    }

    private fun selectsNsfw(data: LibraryPresentation, category: LibraryCategory) = category == LibraryCategory.Nsfw ||
        data.collections.selected == LibraryCollection.Custom && data.collections.custom?.category == LibraryCategory.Nsfw

    fun searchWall() {
        val access = model.playbackAccess() ?: return
        val field = actions.textField(text(R.string.screen_query), model.libraryTerm)
        actions.editDialog(text(R.string.library_search), listOf(field.layout), text(R.string.ui_search), listOf(field),
            valid = { true }) {
            if (model.playbackAccess() == access && model.location.libraryFileId == null) model.searchLibrary(field.value.trim())
        }
    }

    fun folders() {
        val access = model.playbackAccess() ?: return
        val configured = model.library?.takeIf { it.owner == access.owner }?.sources.orEmpty()
        actions.choices(text(R.string.library_sources), buildList {
            add(Choice(text(R.string.library_add), Symbol.Plus, opensSubmenu = true) { add() })
            configured.forEach { source ->
                val count = source.files?.size
                val status = if (count == null) text(R.string.library_source_pending)
                    else context.resources.getQuantityString(R.plurals.library_source_video_count, count, count)
                val detail = listOfNotNull(status, text(R.string.library_follow_on).takeIf { source.follow }).joinToString(" · ")
                add(Choice(source.folder.name, Symbol.Folder, detail, submenu = {
                    if (model.playbackAccess() != access) emptyList() else sourceOptions(access, source)
                }))
            }
        })
    }

    fun add() {
        val access = model.playbackAccess() ?: return
        val location = model.location
        fun current() = location === model.location && model.playbackAccess() == access &&
            context.appPrivacy?.state?.value?.locked != true
        actions.show(CloudFolderPicker(context, text(R.string.library_add), CloudFolderSelection.Destination(
            text(R.string.library_add_destination), excluded = emptySet(),
            confirmLabel = text(R.string.library_use_this_folder), confirm = { folder ->
                if (current()) model.changeLibrarySource(access, folder)
            }),
            readFolder = { readSourceDirectory(access, it) },
            isCurrentAccount = ::current,
        ).dialog)
    }

    private fun openDirectoryCache() = context.startActivity(settingsIntent(context, SettingsSection.Cache))

    private suspend fun readSourceDirectory(access: PlaybackAccess, parent: String): List<CloudFile> =
        model.readCachedFileTreeFolder(access, parent) ?: error(text(R.string.library_directory_cache_missing))

    fun addFolder(file: CloudFile) {
        val access = model.playbackAccess() ?: return
        model.changeLibrarySource(access, Folder(file.id, file.name))
        model.notice = text(R.string.library_added)
    }

    private fun sourceOptions(access: PlaybackAccess, source: LibrarySource): List<Choice> {
        fun current() = model.playbackAccess() == access && model.page == Page.Library
        return listOf(
            Choice(text(R.string.library_excluded_folders), Symbol.Folder, context.resources.getQuantityString(
                R.plurals.library_excluded_folder_count, source.excludedFolderIds.size, source.excludedFolderIds.size),
                opensSubmenu = true) {
                val route = model.location
                val privacyEpoch = context.appPrivacy?.accessEpoch
                fun canEdit() = current() && route === model.location &&
                    context.appPrivacy?.state?.value?.locked != true && privacyEpoch == context.appPrivacy?.accessEpoch
                showLibraryExcludedFolders(context, actions, source.folder, source.excludedFolderIds,
                    readFolder = { readSourceDirectory(access, it) },
                    isCurrent = ::canEdit,
                    onSave = { model.changeLibraryExclusions(access, source, it) },
                )
            },
            Choice(text(if (source.follow) R.string.library_unfollow else R.string.library_follow), Symbol.Clock,
                if (source.follow) null else text(R.string.library_follow_description)) {
                if (current()) {
                    if (!source.follow) (context as? MainActivity)?.askLibraryNotifications()
                    model.changeLibrarySource(access, source.folder, follow = !source.follow)
                }
            },
            Choice(text(R.string.library_remove), Symbol.Trash, dangerous = true) {
                if (current()) actions.confirm(text(R.string.library_remove),
                    text(R.string.library_remove_source_confirmation, source.folder.name), text(R.string.library_remove_source_action),
                    dangerous = true) {
                    if (current()) model.changeLibrarySource(access, source.folder, include = false)
                }
            },
        )
    }

    fun filters() {
        val access = model.playbackAccess() ?: return
        val state = model.library?.takeIf { it.owner == access.owner }?.collections
        val location = model.location
        val privacy = context.appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = model.page == Page.Library && model.location === location && model.playbackAccess() == access &&
            privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
        actions.choices(text(R.string.library_filter), buildList {
            add(Choice(text(R.string.library_category), model.libraryCategory.filterSymbol, text(model.libraryCategory.label),
                submenu = {
                    if (!current()) emptyList() else listOf(Choice(text(R.string.library_exclude_categories), Symbol.ViewOptions,
                        model.excludedCategories.joinToString(" · ") { text(it.label) }, opensSubmenu = true) {
                        if (current()) showCategoryExclusions(context, actions, model.excludedCategories) {
                            if (current()) model.excludeCategories(it)
                        }
                    }) + LibraryCategory.entries.filterNot { it in model.excludedCategories }.map { category ->
                        Choice(text(category.label), category.filterSymbol, selected = model.libraryCategory == category) {
                            if (current()) {
                                if (category == LibraryCategory.Nsfw) model.openLibraryBrowse(LibraryBrowsePage.Category(category))
                                else model.libraryCategory = category
                            }
                        }
                    }
                }))
            add(Choice(text(R.string.library_color), Symbol.Tag, text(model.libraryLabel?.label ?: R.string.library_any_label),
                submenu = {
                    if (!current()) emptyList() else (listOf<MediaLabel?>(null) + MediaLabel.entries).map { label ->
                        Choice(text(label?.label ?: R.string.library_any_label), Symbol.Tag, selected = label == model.libraryLabel) {
                            if (current()) model.libraryLabel = label
                        }
                    }
                }))
            if (state == null) return@buildList
            LibraryCollection.entries.forEach { preset ->
                val configure = preset == LibraryCollection.Custom && state.custom == null
                add(Choice(presetTitle(preset, state), preset.filterSymbol,
                    detail = when (preset) {
                        LibraryCollection.Recent -> text(R.string.library_collection_days, 30)
                        LibraryCollection.Unwatched -> text(R.string.library_unwatched_evidence)
                        else -> null
                    }, selected = preset == state.selected, opensSubmenu = configure,
                    separated = preset == LibraryCollection.All) {
                    if (current()) {
                        if (configure) editRule(null, ::current) else model.selectLibraryCollection(preset)
                    }
                })
            }
            if (state.custom != null) add(Choice(text(R.string.library_collection_edit), Symbol.Rename,
                opensSubmenu = true) { if (current()) editRule(state.custom, ::current) })
        })
    }

    private fun presetTitle(preset: LibraryCollection, state: LibraryCollections): String = when (preset) {
        LibraryCollection.All -> text(R.string.library_collection_all)
        LibraryCollection.Custom -> state.custom?.title ?: text(preset.label)
        else -> text(preset.label)
    }

    private fun editRule(prior: LibraryRule?, current: () -> Boolean) {
        val title = actions.textField(text(R.string.library_collection_name), prior?.title.orEmpty())
        title.edit.filters = arrayOf(InputFilter.LengthFilter(64))
        fun spinner(labels: List<String>, selected: Int) = AppCompatSpinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
            minimumHeight = context.controlTouchSize
            setSelection(selected.coerceAtLeast(0))
        }
        val categories = LibraryCategory.entries
        val colors = listOf<MediaLabel?>(null) + MediaLabel.entries
        val statuses = LibraryWatchCondition.entries
        val intervals = listOf(null, 7, 30, 90)
        val kind = spinner(categories.map { text(it.label) }, prior?.category?.ordinal ?: 0)
        val color = spinner(colors.map { text(it?.label ?: R.string.library_any_label) }, colors.indexOf(prior?.label))
        val watch = spinner(statuses.map { text(it.label) }, prior?.watch?.ordinal ?: 0)
        val date = spinner(intervals.map { it?.let { days -> text(R.string.library_collection_days, days) }
            ?: text(R.string.library_collection_any_date) }, intervals.indexOf(prior?.days))
        actions.editDialog(text(R.string.library_collection_edit), listOf(
            title.layout, context.label(text(R.string.library_category)), kind,
            context.label(text(R.string.library_color)), color,
            context.label(text(R.string.library_collection_watch)), watch,
            context.label(text(R.string.ui_created_time)), date,
        ), text(R.string.ui_save), listOf(title), valid = { title.value.isNotBlank() }) {
            if (current()) model.selectLibraryCollection(LibraryCollection.Custom, LibraryRule(title.value.trim(),
                categories[kind.selectedItemPosition], colors[color.selectedItemPosition],
                statuses[watch.selectedItemPosition], intervals[date.selectedItemPosition]))
        }
    }

    fun randomOptions() {
        val access = model.playbackAccess() ?: return
        val data = model.library?.takeIf { it.owner == access.owner } ?: return
        fun current() = model.page == Page.Library && model.playbackAccess() == access &&
            context.appPrivacy?.state?.value?.locked != true
        val random = model.libraryRandomSeed != null
        val category = model.libraryCategory
        val found = matchingWorks(data, category, model.libraryLabel, model.libraryTerm)
        val works = if (selectsNsfw(data, category)) found else found.filterNot(data::isNsfw)
        if (works.isEmpty()) {
            if (random) model.shuffleLibrary(false) else actions.result(text(R.string.library_random), text(R.string.library_collection_empty))
            return
        }
        actions.choices(text(R.string.library_random), buildList {
            add(Choice(text(R.string.library_random_one), Symbol.Play) {
                if (current()) preview(works.random().media.first().file, data.owner)
            })
            add(Choice(text(if (random) R.string.library_random_again else R.string.library_random_browse), Symbol.ViewOptions) {
                if (current()) model.shuffleLibrary(true)
            })
            if (random) add(Choice(text(R.string.library_random_exit), Symbol.Back) {
                if (current()) model.shuffleLibrary(false)
            })
        })
    }

    private fun preview(file: CloudFile, owner: String) {
        val access = model.playbackAccess()?.takeIf { it.owner == owner } ?: return
        if (model.page != Page.Library || context.appPrivacy?.state?.value?.locked == true) return
        actions.show(libraryClipDialog(context, model, access, file) { play(file) })
    }

    fun annotation(file: CloudFile) {
        val access = model.playbackAccess() ?: return
        model.readLibraryAnnotation(access, file.id) { prior -> editAnnotation(access, file, prior) }
    }

    private fun editAnnotation(access: PlaybackAccess, file: CloudFile, prior: MediaAnnotation) {
        val note = actions.textField(text(R.string.library_note), prior.note, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        note.edit.setSingleLine(false)
        note.edit.minLines = 2
        note.edit.maxLines = 5
        note.edit.filters = arrayOf(InputFilter.LengthFilter(1200))
        var selected = prior.label
        val swatch = context.label().apply {
            minimumHeight = context.controlTouchSize
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(context.dp(12), 0, context.dp(12), 0)
            selectableBackground()
        }
        fun showColor() {
            swatch.text = text(selected?.label ?: R.string.library_no_label)
            val dot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(selected?.color ?: context.themeColor(MaterialResources.attr.colorOutlineVariant, Color.GRAY))
                setBounds(0, 0, context.dp(12), context.dp(12))
            }
            swatch.setCompoundDrawablesRelative(dot, null, null, null)
            swatch.compoundDrawablePadding = context.dp(10)
        }
        showColor()
        swatch.setOnClickListener {
            val options = listOf<MediaLabel?>(null) + MediaLabel.entries
            PopupMenu(context, swatch).apply {
                options.forEachIndexed { index, option ->
                    menu.add(0, index, index, text(option?.label ?: R.string.library_no_label))
                }
                menu.setGroupCheckable(0, true, true)
                menu.getItem(options.indexOf(selected)).isChecked = true
                setOnMenuItemClickListener { item ->
                    selected = options[item.itemId]
                    showColor()
                    true
                }
                show()
            }
        }
        actions.editDialog(text(R.string.library_annotation), listOf(context.label(file.name, 14f), swatch, note.layout),
            text(R.string.ui_save), listOf(note), valid = { true }) {
            model.writeLibraryAnnotation(access, file.id, MediaAnnotation(selected, note.edit.text.toString().trim()))
        }
    }

    fun show(work: LibraryWork, data: LibraryPresentation) {
        if (model.playbackAccess()?.owner == data.owner && context.appPrivacy?.state?.value?.locked != true) {
            model.openLibraryWork(work.media.first().file.id)
        }
    }

    fun detailRows(data: LibraryPresentation?, fileId: String, season: Int?, metadata: Map<Int, TmdbEpisode>, format: LibraryFormatResult?,
                   tmdbDetails: TmdbDetails?, metadataLoading: Boolean,
                   loading: Boolean, thumbnails: Boolean, adultCover: Bitmap?,
                   stillsExpanded: Boolean = false, toggleStills: (() -> Unit)? = null): List<WorkspaceRow> = buildList {
        val access = model.playbackAccess()?.takeIf { it.owner == data?.owner }
        val route = model.location
        val work = data?.workContaining(fileId)
        if (data == null || access == null || work == null) {
            add(WorkspaceRow(text(if (loading) R.string.library_loading else R.string.library_work_missing), icon = Symbol.Movie))
            return@buildList
        }
        fun current() = currentDetail(access, route)
        val adultMatch = data.adultMetadata(work)
        val match = data.tmdbMatch(work)
        val identity = data.tmdbIdentity(work)
        val showTmdbImages = model.tmdbCatalog.hasToken()
        val rich = tmdbDetails?.takeIf { it.identity == identity && showTmdbImages }
        val art = data.artwork(work)
        val tmdbScope = model.libraryTmdbScope()
        val title = data.displayTitle(work)
        val seasons = work.seasons
        val shownSeason = seasons.firstOrNull { (it.number ?: -1) == season } ?: seasons.first()
        // A shelf can contain both standalone films and seasons, including animation.
        val series = seasons.any { it.number != null } || work.category == LibraryCategory.Series ||
            work.category == LibraryCategory.Anime || work.local?.category == LibraryCategory.Series
        val slots = if (series) shownSeason.slots else seasons.flatMap { it.slots }
        val first = slots.first().versions.first()
        val resume = data.resumeFor(work.media)
        val primary = work.media.firstOrNull { it.file.id == resume?.fileId } ?: first
        val formatTarget = LibraryFormatTarget(access, route, primary.file.id, primary.file.modified, primary.file.fileSize)
        model.lookupLibraryFormat(formatTarget)
        val formats = format?.takeIf { it.target == formatTarget }?.file?.labels(context).orEmpty()
        val primarySlot = seasons.asSequence().flatMap { it.slots.asSequence() }.first { primary in it.versions }
        val playLabel = when {
            resume == null && !series -> text(R.string.library_play)
            resume == null -> text(R.string.library_play_part, partName(primarySlot.part, work))
            !series -> text(R.string.library_continue)
            else -> text(R.string.library_continue_part, partName(primarySlot.part, work))
        }
        val subtitle = adultMatch?.let { entry ->
            listOfNotNull(entry.number.takeIf(String::isNotBlank), entry.release.takeIf(String::isNotBlank),
                entry.duration?.let { context.getString(R.string.library_runtime_minutes, it) }).joinToString(" · ")
        } ?: tmdb.headline(rich, work, match, data.categoryOf(work))
        add(WorkspaceRow(title, libraryHero = LibraryHero(
            match?.backdrop?.takeIf { showTmdbImages }?.let { TmdbPoster(data.owner, it, model.tmdbClient, TmdbArt.Backdrop) },
            (art.poster?.path ?: match?.poster)?.takeIf { showTmdbImages }?.let { TmdbPoster(data.owner, it, model.tmdbClient) }, title,
            subtitle, playLabel, resume, { if (current()) openPlayback(primary.file, resume, ::current) },
            (if (series) seasons else emptyList()).map { option ->
                val label = when (val number = option.number) {
                    null -> text(R.string.library_other_parts)
                    0 -> text(R.string.screen_special)
                    else -> text(R.string.screen_season_value, number)
                }
                Choice(label,
                    Symbol.Movie, selected = option == shownSeason) { if (current()) model.selectLibrarySeason(option.number ?: -1) }
            }, formats, art.hero?.takeIf { showTmdbImages }?.poster(data.owner, model.tmdbClient),
            adultCover.takeIf { adultMatch != null },
            expectsPoster = data.metaTubePoster(work) != null || data.thePornDbPoster(work) != null,
            fileId = route.libraryFileId)))
        if (!series) {
            val films = slots.flatMap { it.versions }
            val onlyFilm = films.singleOrNull()
            if (onlyFilm != null) {
                val file = onlyFilm.file
                val detail = listOfNotNull(file.name, file.fileSize?.takeIf { it > 0uL }?.let(::readableBytes)).joinToString("\n")
                add(WorkspaceRow(text(R.string.library_film_file), detail, Symbol.Document, fileId = file.id,
                    action = { if (current()) choicesForFile(access, file, resume) }))
            } else {
                for (slot in slots) {
                    val number = slot.part?.episode
                    val label = number?.let { text(R.string.library_part_number, it) }
                        ?: text(R.string.library_available_versions)
                    add(WorkspaceRow(label, section = true))
                    slot.versions.forEach { version ->
                        val file = version.file
                        val detail = listOfNotNull(file.name, versionDetail(version, data)).joinToString("\n")
                        add(WorkspaceRow(editionLabel(file.name, version.parsed.height), detail, Symbol.Play, fileId = file.id,
                            overflow = { if (current()) choicesForFile(access, file, data.resumeFor(listOf(version))) },
                            action = { if (current()) openPlayback(file, data.resumeFor(listOf(version)), ::current) }))
                    }
                }
            }
        } else {
            val byId = slots.associateBy { it.versions.first().file.id }
            val records = byId.map { (id, slot) ->
                val label = partName(slot.part, work)
                val episode = metadata[slot.part?.episode]?.takeIf { slot.part?.kind == ScreenKind.Episode }
                val saved = data.resumeFor(slot.versions)
                val count = context.resources.getQuantityString(R.plurals.library_versions, slot.versions.size, slot.versions.size)
                    .takeIf { slot.versions.size > 1 }
                val playbackDuration = saved?.durationMs?.takeIf { it > 0 }
                val duration = playbackDuration?.let(::elapsedPlaybackTime)
                    ?: episode?.runtimeMinutes?.let { text(R.string.library_runtime_minutes, it) }
                val position = saved?.resumeMs
                val progress = position?.let { at ->
                    playbackDuration?.takeIf { it > at }?.let { libraryProgressValue(at, it) }
                }
                val episodeNumber = slot.part?.episode?.let { first ->
                    slot.part.lastEpisode?.let { text(R.string.screen_episode_range, first, it) }
                        ?: text(R.string.screen_episode_value, first)
                }
                val episodeTitle = episode?.name?.takeIf(String::isNotBlank)
                val info = listOfNotNull(episodeNumber.takeIf { episodeTitle != null }, duration).joinToString(" · ")
                val state = when {
                    position != null && progress == null && saved.fileId != resume?.fileId -> elapsedPlaybackTime(position)
                    position == null && slot.versions.any { version ->
                        data.watchStatus(version.file.id) == LibraryWatchCondition.Finished
                    } -> text(R.string.watch_finished)
                    else -> null
                }
                val details = listOfNotNull(info.takeIf(String::isNotBlank), listOfNotNull(count, state)
                    .joinToString(" · ").takeIf(String::isNotBlank)).joinToString("\n")
                val art = episode?.still?.takeIf { showTmdbImages }?.let { TmdbPoster(data.owner, it, model.tmdbClient, TmdbArt.Still) }
                val preview = slot.versions.firstNotNullOfOrNull { it.file.takeIf { file -> file.thumbnail != null } }
                    ?.let { PreviewFile(it, canRefreshLink = false) }.takeIf { thumbnails }
                val resumeLabel = position?.let { text(R.string.library_resume_at, elapsedPlaybackTime(it)) }
                // The active season is already shown above the shelf. Keep it in TalkBack's label.
                val title = episodeTitle ?: episodeNumber?.takeIf { seasons.size > 1 } ?: label
                val spoken = listOfNotNull(label, episodeTitle, duration, count, state, resumeLabel)
                    .filter(String::isNotBlank).distinct().joinToString(", ")
                LibraryEpisodeCard(id, title, details, art, preview, progress, resumeLabel, spoken)
            }
            fun playEpisode(id: String) {
                val slot = byId[id] ?: return
                val saved = data.resumeFor(slot.versions)
                val file = slot.versions.firstOrNull { it.file.id == saved?.fileId }?.file ?: slot.versions.first().file
                if (current()) openPlayback(file, saved, ::current)
            }
            add(WorkspaceRow(text(R.string.library_available_episodes), libraryShelf = LibraryEpisodeShelf(
                "$fileId:${shownSeason.number}", records, ::playEpisode,
                options = { id -> byId[id]?.takeIf { current() }?.let { slot ->
                    val seasonNumber = shownSeason.number
                    val episode = slot.part?.episode?.takeIf { slot.part.kind == ScreenKind.Episode && slot.part.lastEpisode == null }
                    val images = if (identity?.kind == TmdbKind.Tv && tmdbScope != null && showTmdbImages &&
                        seasonNumber != null && episode != null) {
                        Choice(text(R.string.tmdb_episode_images), Symbol.Image, opensSubmenu = true) {
                            if (current()) tmdb.episodeImages(tmdbScope, identity, seasonNumber, episode, metadata[episode]?.still)
                        }
                    } else null
                    versions(access, partName(slot.part, work), slot.versions, data, images)
                } },
                all = { if (current()) actions.choices(text(R.string.library_all_episodes), records.map { card ->
                    Choice(card.title, Symbol.Play, card.detail) { playEpisode(card.id) }
                }) },
            )))
        }
        val overview = (work.local?.summary ?: adultMatch?.summary ?: rich?.overview ?: match?.overview)?.takeIf(String::isNotBlank)
        if (overview != null) {
            add(WorkspaceRow(text(R.string.library_synopsis), overview, Symbol.Info,
                action = { if (current()) actions.result(title, overview) }))
        } else if (work.local == null && metadataLoading && showTmdbImages && work.metadata.allows(LibraryMetadataProvider.Tmdb) && adultMatch == null) {
            add(WorkspaceRow(text(R.string.library_synopsis), libraryPlaceholder = true))
        }
        if (work.local == null && metadataLoading && showTmdbImages && work.metadata.allows(LibraryMetadataProvider.Tmdb) && rich == null && adultMatch == null) {
            add(WorkspaceRow(text(R.string.tmdb_crew), libraryPlaceholder = true))
            add(WorkspaceRow(text(R.string.tmdb_cast), libraryPlaceholder = true))
            add(WorkspaceRow(text(R.string.tmdb_backdrops), libraryPlaceholder = true))
        }
        if (adultMatch != null) {
            fun links(label: Int, names: List<String>, filter: (String) -> LibraryNsfwFilter) {
                val values = names.map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() }
                if (values.isEmpty()) return
                add(WorkspaceRow(text(label), section = true))
                add(WorkspaceRow(text(label), facets = values.associateWith { name ->
                    { if (current()) com.snaix.pikpak.LibraryWindow.open(context, model, model.browseRelated(filter(name))) }
                }))
            }
            // Start collapsed on every visit. The home page never requests these images.
            val stills = data.stills(work)
            if (stills.isNotEmpty() && toggleStills != null) {
                val label = text(R.string.metadata_stills, stills.size)
                val cards = if (!stillsExpanded) emptyList() else stills.mapIndexed { index, poster ->
                    LibraryEpisodeCard(index.toString(), "", "", null, null, null, null,
                        text(R.string.tmdb_gallery_page, index + 1, stills.size), adultPoster = poster)
                }
                add(WorkspaceRow(label, libraryShelf = LibraryEpisodeShelf(
                    key = "${data.owner}:stills:$fileId", cards = cards, title = label,
                    expanded = stillsExpanded, toggle = toggleStills,
                    open = { index ->
                        if (current()) showArtworkPager(context, actions, label, StillPages(context, stills),
                            index.toIntOrNull() ?: 0, sensitive = true)
                    },
                )))
            }
            if (adultMatch is MetaTubeMatch) {
                if (adultMatch.director.isNotBlank()) add(WorkspaceRow(text(R.string.metadata_director), adultMatch.director, Symbol.Person))
                if (adultMatch.series.isNotBlank()) add(WorkspaceRow(text(R.string.metadata_series), adultMatch.series, Symbol.Movie))
            }
            links(R.string.tmdb_cast, adultMatch.cast) { LibraryNsfwFilter(actor = it) }
            links(R.string.library_nsfw_tags_title, adultMatch.genres) { LibraryNsfwFilter(tags = setOf(it)) }
            val source = when (adultMatch) {
                is MetaTubeMatch -> {
                    val movie = adultMatch.movie
                    val site = if (movie.local) SourceCatalog.entries(context).find { it.provider == movie.provider } else null
                    text(R.string.metatube_source, site?.label ?: movie.provider.removePrefix("Go_"))
                }
                is ThePornDbMatch -> text(R.string.theporndb_source, text(R.string.metadata_theporndb))
                else -> null
            }
            source?.let { add(WorkspaceRow(it, adultMatch.studio.takeIf(String::isNotBlank), Symbol.Info)) }
        } else if (work.local != null) {
            if (work.local.cast.isNotEmpty()) add(WorkspaceRow(text(R.string.tmdb_cast), work.local.cast.joinToString(" · "), Symbol.Person))
            if (work.local.genres.isNotEmpty()) add(WorkspaceRow(text(R.string.library_nsfw_tags_title), work.local.genres.joinToString(" · "), Symbol.Tag))
        } else if (tmdbScope != null) addAll(tmdb.rows(tmdbScope, match, rich))
    }

    private fun currentDetail(access: PlaybackAccess, route: WorkspaceLocation) =
        model.playbackAccess() == access && model.location === route && context.appPrivacy?.state?.value?.locked != true

    private fun editionLabel(name: String, height: Int?): String {
        val flags = name.substringBeforeLast('.').uppercase(Locale.ROOT).split(Regex("[^A-Z0-9]+")).toSet()
        return listOfNotNull(
            when {
                "4K" in flags || "2160P" in flags -> "4K"
                height != null -> "${height}p"
                else -> flags.firstOrNull { it.matches(Regex("[0-9]{3,4}P")) }?.lowercase()
            },
            listOf("DCPRip", "BluRay", "REMUX", "HEVC", "AV1", "HDR", "Dolby Vision")
                .filter { it.uppercase(Locale.ROOT) in flags || name.contains("[$it]", true) }
                .joinToString(" · ").takeIf(String::isNotBlank),
            text(R.string.library_chinese_subs).takeIf {
                flags.any { it in setOf("C", "UC", "CU", "CHS", "CHT") } || "中字" in name || "中文字幕" in name
            },
            text(R.string.library_uncensored).takeIf {
                flags.any { it in setOf("U", "UC", "CU", "UNCENSORED") } || "无码" in name || "無碼" in name
            },
        ).joinToString(" · ").ifEmpty { name.substringAfterLast('.', "").uppercase(Locale.ROOT).ifEmpty { name } }
    }

    private fun versionDetail(version: ScreenMedia, data: LibraryPresentation): String? {
        val file = version.file
        val note = data.annotations[file.id]
        val tech = version.parsed
        return listOfNotNull(file.fileSize?.takeIf { it > 0uL }?.let(::readableBytes), tech.height?.let { "${it}p" }, tech.codec, tech.releaseGroup,
            status(file.id, data).takeUnless { it == text(R.string.library_watch_unknown) },
            note?.label?.let { text(it.label) }, note?.note?.takeIf(String::isNotBlank),
        ).joinToString(" · ").ifBlank { null }
    }

    private fun versions(access: PlaybackAccess, title: String, items: List<ScreenMedia>, data: LibraryPresentation,
                         images: Choice? = null) {
        actions.choices(title, items.map { version ->
            val file = version.file
            Choice(file.name, Symbol.Play, versionDetail(version, data), opensSubmenu = true) {
                if (model.playbackAccess() == access) choicesForFile(access, file, data.resumeFor(listOf(version)))
            }
        } + listOfNotNull(images))
    }

    private fun choicesForFile(access: PlaybackAccess, file: CloudFile, resume: WatchRecord? = null) {
        val route = model.location
        actions.choices(file.name, listOf(
            Choice(text(R.string.screen_play_version), Symbol.Play) {
                if (currentDetail(access, route)) openPlayback(file, resume) { currentDetail(access, route) }
            },
            Choice(text(R.string.library_clip), Symbol.Video) { if (model.playbackAccess() == access) preview(file, access.owner) },
            Choice(text(R.string.library_annotation), Symbol.Rename) { if (model.playbackAccess() == access) annotation(file) },
            Choice(text(R.string.screen_catalog), Symbol.Info) { if (model.playbackAccess() == access) actions.screenCatalog.open(file) },
            Choice(text(R.string.search_show_in_folder), Symbol.Folder) { if (model.playbackAccess() == access) model.showInFolder(file) },
        ))
    }

    private fun partName(part: ScreenPart?, work: LibraryWork): String {
        val title = when (part?.kind) {
            ScreenKind.Film, null -> work.year?.let { "${work.title} ($it)" } ?: work.title
            ScreenKind.Episode -> text(R.string.screen_episode)
            ScreenKind.Special -> text(R.string.screen_special)
            ScreenKind.Ova -> text(R.string.screen_ova)
            ScreenKind.Oad -> text(R.string.screen_oad)
            ScreenKind.Collection -> text(R.string.screen_collection)
        }
        if (part?.kind == null || part.kind == ScreenKind.Film) return title
        return listOfNotNull(part.season?.let { text(R.string.screen_season_value, it) },
            if (part.kind != ScreenKind.Episode || part.episode == null) title else null,
            part.episode?.let { first -> part.lastEpisode?.let { text(R.string.screen_episode_range, first, it) }
                ?: text(R.string.screen_episode_value, first) }).joinToString(" · ")
    }

    fun progress(items: List<ScreenMedia>, data: LibraryPresentation): String? {
        val ids = items.map { it.file.id }
        for (condition in listOf(LibraryWatchCondition.InProgress, LibraryWatchCondition.Finished, LibraryWatchCondition.Unwatched)) {
            val id = ids.firstOrNull { data.watchStatus(it) == condition }
            if (id != null) return status(id, data)
        }
        return text(R.string.library_watch_unknown).takeIf { ids.isNotEmpty() }
    }

    private fun status(id: String, data: LibraryPresentation): String = when (val condition = data.watchStatus(id)) {
        LibraryWatchCondition.InProgress -> data.history[id].let { watchProgress(it?.positionMs, it?.durationMs) }
        else -> text(condition.label)
    }

    private fun text(id: Int) = context.getString(id)
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
}

internal val LibraryCategory.label: Int
    get() = when (this) {
        LibraryCategory.All -> R.string.library_all
        LibraryCategory.Films -> R.string.library_films
        LibraryCategory.Series -> R.string.library_series
        LibraryCategory.Anime -> R.string.library_anime
        LibraryCategory.Variety -> R.string.library_variety
        LibraryCategory.Concerts -> R.string.library_concerts
        LibraryCategory.Documentaries -> R.string.library_documentaries
        LibraryCategory.Unclassified -> R.string.library_unclassified
        LibraryCategory.Nsfw -> R.string.library_nsfw
    }

private val LibraryCategory.filterSymbol: Symbol
    get() = when (this) {
        LibraryCategory.All -> Symbol.GridView
        LibraryCategory.Films -> Symbol.Movie
        LibraryCategory.Series -> Symbol.Video
        LibraryCategory.Anime -> Symbol.Image
        LibraryCategory.Variety -> Symbol.Star
        LibraryCategory.Concerts -> Symbol.Audio
        LibraryCategory.Documentaries -> Symbol.Link
        LibraryCategory.Unclassified -> Symbol.Folder
        LibraryCategory.Nsfw -> Symbol.Lock
    }

private val LibraryCollection.filterSymbol: Symbol
    get() = when (this) {
        LibraryCollection.All -> Symbol.ListView
        LibraryCollection.Recent -> Symbol.Clock
        LibraryCollection.Unfinished -> Symbol.Pause
        LibraryCollection.Unwatched -> Symbol.Play
        LibraryCollection.Custom -> Symbol.ViewOptions
    }

internal val LibraryBrowsePage?.isNsfwBrowse: Boolean
    get() = this is LibraryBrowsePage.Category && value == LibraryCategory.Nsfw

internal val MediaLabel.label: Int
    get() = when (this) {
        MediaLabel.Red -> R.string.library_red
        MediaLabel.Orange -> R.string.library_orange
        MediaLabel.Green -> R.string.library_green
        MediaLabel.Blue -> R.string.library_blue
        MediaLabel.Purple -> R.string.library_purple
    }
