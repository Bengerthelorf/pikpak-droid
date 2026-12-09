package com.snaix.pikpak

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.text.Collator
import java.time.Instant
import java.util.Locale
import java.util.UUID

internal enum class MediaLabel(val color: Int) {
    Red(0xffdb515a.toInt()), Orange(0xffed8928.toInt()), Green(0xff31956d.toInt()),
    Blue(0xff437bdd.toInt()), Purple(0xff9565c8.toInt()),
}

internal data class MediaAnnotation(val label: MediaLabel? = null, val note: String = "") {
    val empty get() = label == null && note.isEmpty()
}

internal data class LibrarySource(
    val folder: Folder,
    val revision: String = UUID.randomUUID().toString(),
    val follow: Boolean = false,
    val baseline: Boolean = false,
    val files: List<CloudFile>? = null,
    val metadata: LibraryMetadataPolicy = LibraryMetadataPolicy(),
    val folderParents: Map<String, String> = emptyMap(),
)

internal data class LibrarySnapshot(
    val folder: Folder,
    val files: List<CloudFile>,
    val folderParents: Map<String, String> = emptyMap(),
)
internal data class LibraryNotice(val source: String, val revision: String, val count: Int)

internal data class LibraryAccount(
    val sources: List<LibrarySource> = emptyList(),
    val annotations: Map<String, MediaAnnotation> = emptyMap(),
    val seen: Set<String> = emptySet(),
)

internal class MediaLibraryStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "media-library")
    private fun file(owner: String) = AtomicFile(File(directory, "${digestKey("media-library", owner)}.json"))

    fun read(owner: String): LibraryAccount = synchronized(lock) {
        val source = try {
            JSONObject(file(owner).readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            return@synchronized LibraryAccount()
        }
        check(source.getInt("version") == 1 && source.getString("owner") == owner)
        val sources = source.getJSONArray("sources").objects().map { row ->
            val parents = row.optJSONObject("folderParents")?.let { tree ->
                tree.keys().asSequence().associateWith(tree::getString)
            }.orEmpty()
            LibrarySource(Folder(row.getString("id"), row.getString("name")), row.getString("revision"),
                row.getBoolean("follow"), row.getBoolean("baseline"), row.optJSONArray("files")?.objects()?.map(CloudFile::from),
                LibraryMetadataPolicy.from(row.optJSONObject("metadata")), parents)
        }
        val annotations = source.getJSONObject("annotations")
        LibraryAccount(sources, annotations.keys().asSequence().associateWith { id ->
            val metadata = annotations.getJSONObject(id)
            MediaAnnotation(metadata.stringOrNull("label")?.let(MediaLabel::valueOf), metadata.optString("note"))
        }, source.getJSONArray("seen").let { ids -> (0 until ids.length()).mapTo(mutableSetOf(), ids::getString) })
    }

    fun edit(owner: String, change: (LibraryAccount) -> LibraryAccount): LibraryAccount = synchronized(lock) {
        val current = read(owner)
        change(current).also { if (it != current) write(owner, it) }
    }

    fun apply(owner: String, expected: List<LibrarySource>, snapshots: Map<String, LibrarySnapshot>): List<LibraryNotice> {
        require(expected.isNotEmpty() && expected.map { it.folder.id }.toSet() == snapshots.keys)
        val notices = mutableListOf<LibraryNotice>()
        edit(owner) { previous ->
            val currentById = previous.sources.associateBy { it.folder.id }
            // Structural edits and newer snapshots invalidate earlier reads.
            if (expected.any { currentById[it.folder.id] != it }) return@edit previous
            val seen = previous.seen.toMutableSet()
            val claimed = mutableSetOf<String>()
            val sources = previous.sources.map { source ->
                val snapshot = snapshots[source.folder.id] ?: return@map source
                val ids = snapshot.files.map(CloudFile::id)
                if (source.follow && source.baseline) {
                    val count = ids.count { it !in previous.seen && claimed.add(it) }
                    if (count > 0) notices += LibraryNotice(source.folder.id, source.revision, count)
                }
                seen.addAll(ids)
                source.copy(folder = snapshot.folder, files = snapshot.files, baseline = source.follow,
                    folderParents = snapshot.folderParents)
            }
            previous.copy(sources = sources, seen = seen)
        }
        return notices
    }

    fun clear(owner: String) = synchronized(lock) { file(owner).delete() }

    private fun write(owner: String, data: LibraryAccount) {
        val notes = JSONObject()
        data.annotations.forEach { (id, value) ->
            notes.put(id, JSONObject().put("label", value.label?.name).put("note", value.note))
        }
        val sources = JSONArray(data.sources.map { source ->
            JSONObject().put("id", source.folder.id).put("name", source.folder.name).put("follow", source.follow)
                .put("baseline", source.baseline).put("revision", source.revision).put("files",
                    source.files?.let { rows -> JSONArray(rows.map(CloudFile::listingJson)) })
                .put("metadata", source.metadata.json())
                .put("folderParents", JSONObject(source.folderParents))
        })
        writeAtomic(file(owner).baseFile, JSONObject().put("version", 1).put("owner", owner)
            .put("sources", sources).put("seen", JSONArray(data.seen)).put("annotations", notes))
    }

    companion object { private val lock = Any() }
}

/** Produce a complete snapshot of this chosen directory and its descendants, or discard the attempt. */
internal suspend fun snapshotLibraryFolder(
    folder: Folder,
    read: suspend (String) -> JSONArray,
): LibrarySnapshot? {
    val pending = ArrayDeque<String>()
    val folderParents = mutableMapOf<String, String>()
    val files = mutableListOf<CloudFile>()
    val ids = mutableSetOf<String>()
    pending += folder.id
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val parent = pending.removeFirst()
        val rows = read(parent)
        val valid = withContext(Dispatchers.Default) {
            for (index in 0 until rows.length()) {
                currentCoroutineContext().ensureActive()
                val value = rows.optJSONObject(index) ?: return@withContext false
                val id = value.stringOrNull("id")?.takeIf(String::isNotBlank) ?: return@withContext false
                val kind = value.stringOrNull("kind") ?: return@withContext false
                if (value.stringOrNull("name").isNullOrBlank() || !ids.add(id) ||
                    value.stringOrNull("parent_id")?.let { it != parent } == true) return@withContext false
                when {
                    kind.endsWith("folder", ignoreCase = true) -> {
                        if (id == folder.id || folderParents.size >= 127) return@withContext false
                        folderParents[id] = parent
                        pending += id
                    }
                    kind.endsWith("file", ignoreCase = true) -> {
                        val file = CloudFile.from(value).copy(parentId = parent)
                        if (file.category == FileCategory.Video) files += file
                    }
                    else -> return@withContext false
                }
                if (ids.size > 20_000) return@withContext false
            }
            true
        }
        if (!valid) return null
    }
    return LibrarySnapshot(folder, files, folderParents)
}

internal enum class LibraryCategory { All, Films, Series, Anime, Unclassified, Nsfw }

internal sealed interface LibraryBrowsePage {
    val title: String

    data object Watching : LibraryBrowsePage {
        override val title get() = appString(R.string.library_recently_watched)
    }

    data object Genres : LibraryBrowsePage {
        override val title get() = appString(R.string.library_genres)
    }

    data class Genre(override val title: String) : LibraryBrowsePage

    data class Category(val value: LibraryCategory) : LibraryBrowsePage {
        override val title get() = appString(value.label)
    }
}

internal enum class LibraryBrowseSort(val label: Int) {
    Added(R.string.library_sort_added), Released(R.string.library_sort_year),
    Rating(R.string.library_sort_rating), Title(R.string.library_sort_title),
    Actor(R.string.library_sort_actor), Tag(R.string.library_sort_tag),
}

internal enum class LibraryBrowseGrouping { None, Released, Added, Actor, Tag }

internal data class LibraryBrowsePresentation(
    val grouping: LibraryBrowseGrouping = LibraryBrowseGrouping.None,
    val sort: LibraryBrowseSort = LibraryBrowseSort.Added,
    val descending: Boolean = true,
) {
    fun save(prefs: SharedPreferences) {
        prefs.edit().putString("library_nsfw_grouping", grouping.name)
            .putString("library_nsfw_sort", sort.name)
            .putBoolean("library_nsfw_descending", descending).apply()
    }

    companion object {
        fun load(prefs: SharedPreferences): LibraryBrowsePresentation {
            val grouping = prefs.getString("library_nsfw_grouping", null)
            val sort = prefs.getString("library_nsfw_sort", null)
            return LibraryBrowsePresentation(
                LibraryBrowseGrouping.entries.firstOrNull { it.name == grouping } ?: LibraryBrowseGrouping.None,
                LibraryBrowseSort.entries.firstOrNull { it.name == sort && it != LibraryBrowseSort.Rating }
                    ?: LibraryBrowseSort.Added,
                prefs.getBoolean("library_nsfw_descending", true),
            )
        }
    }
}

internal data class LibraryBrowseSection(val key: String?, val label: String?, val works: List<LibraryWork>)

internal data class LibraryNsfwBinding(val number: String, val automatic: Boolean)

internal data class LibraryNsfwFilter(val actor: String? = null, val tag: String? = null) {
    fun matches(match: MetaTubeMatch?): Boolean =
        (actor == null || match?.cast?.any { actor.equals(it, ignoreCase = true) } == true) &&
            (tag == null || match?.genres?.any { tag.equals(it, ignoreCase = true) } == true)
}

internal data class LibraryWork(
    val title: String,
    val year: Int?,
    val category: LibraryCategory,
    val media: List<ScreenMedia>,
    val metadata: LibraryMetadataPolicy = LibraryMetadataPolicy(),
) {
    val metaTubeEligible get() = category != LibraryCategory.Series && category != LibraryCategory.Anime

    val seasons = media.groupBy { it.binding?.key?.part ?: it.parsed.part }.map { (part, versions) -> LibrarySlot(part, versions) }
        .sortedWith(compareBy({ it.part?.season ?: -1 }, { it.part?.episode ?: -1 }, { it.part?.kind?.ordinal ?: -1 }))
        .groupBy { slot -> slot.part?.season ?: 1.takeIf { slot.part?.kind == ScreenKind.Episode } }
        .map { (number, slots) -> LibrarySeason(number, slots) }
        .sortedBy { it.number ?: Int.MAX_VALUE }
}

internal data class LibraryPresentation(
    val owner: String,
    val sources: List<LibrarySource>,
    val works: List<LibraryWork>,
    val annotations: Map<String, MediaAnnotation>,
    val history: Map<String, WatchRecord>,
    val incomplete: Boolean,
    val collections: LibraryCollections = LibraryCollections(),
    val finishedLocally: Set<String> = emptySet(),
    val tmdb: Map<String, TmdbWork> = emptyMap(),
    val tmdbLinks: Map<String, TmdbIdentity> = emptyMap(),
    val currentQueueFile: String? = null,
    val tmdbArtwork: Map<String, TmdbWorkArtwork> = emptyMap(),
    val metaTube: Map<String, MetaTubeMatch> = emptyMap(),
    val metaTubeConfiguration: Int = 0,
    val tmdbManualFiles: Set<String> = emptySet(),
    val metadataPolicyRevision: Int = 0,
    val nsfwBindings: Map<String, LibraryNsfwBinding> = emptyMap(),
) {
    private val byFileId = buildMap {
        works.forEach { work -> work.media.forEach { item -> putIfAbsent(item.file.id, work) } }
    }

    fun workContaining(id: String) = byFileId[id]

    private fun fullWork(work: LibraryWork): LibraryWork =
        work.media.firstOrNull()?.let { workContaining(it.file.id) } ?: work

    fun isNsfw(work: LibraryWork): Boolean {
        val full = fullWork(work)
        if (full.metadata.sourceIds?.singleOrNull() == LibraryMetadataProvider.MetaTube.id) return true
        return full.media.any { item ->
            val file = item.file
            val binding = nsfwBindings[file.id] ?: metaTube[file.id]?.let { LibraryNsfwBinding(it.movie.number, it.automatic) }
                ?: return@any false
            !binding.automatic || (metaTubeNumberInFilename(file.name) ?: full.metaTubeNumber())?.let {
                sameMetaTubeNumber(binding.number, it)
            } == true
        }
    }

    fun categoryOf(work: LibraryWork): LibraryCategory {
        if (isNsfw(work)) return LibraryCategory.Nsfw
        val full = fullWork(work)
        val animated = full.category == LibraryCategory.Series && tmdbMatch(full)?.genres.orEmpty().any {
            it == "Animation" || it == "動畫" || it == "动画"
        }
        return if (animated) LibraryCategory.Anime else full.category
    }

    fun resumeFor(media: List<ScreenMedia>): WatchRecord? {
        val candidates = media.mapNotNull { history[it.file.id] }.filter {
            it.fileId !in finishedLocally && !it.finished && it.resumeMs > 0L
        }
        val dated = candidates.mapNotNull { record -> record.updatedAt?.cloudInstant()?.let { it to record } }
        return dated.maxByOrNull { it.first }?.second
            ?: candidates.firstOrNull { it.fileId == currentQueueFile }
            ?: candidates.singleOrNull()
    }

    fun tmdbBinding(work: LibraryWork): TmdbIdentity? = if (work.metadata.allows(LibraryMetadataProvider.Tmdb)) {
        work.media.mapNotNull { tmdbLinks[it.file.id] }.distinct().singleOrNull()
    } else null

    fun hasManualTmdb(work: LibraryWork) = tmdbBinding(work) != null && work.media.any { it.file.id in tmdbManualFiles }

    fun metaTubeBinding(work: LibraryWork): MetaTubeMatch? {
        if (!work.metaTubeEligible || !work.metadata.allows(LibraryMetadataProvider.MetaTube)) return null
        val matches = work.media.mapNotNull { metaTube[it.file.id] }
        val manual = matches.filterNot(MetaTubeMatch::automatic)
        val eligible = manual.ifEmpty {
            val number = work.metaTubeNumber() ?: return null
            matches.filter { sameMetaTubeNumber(it.movie.number, number) }
        }
        return eligible.distinctBy { it.movie.provider to it.movie.id }.singleOrNull()
    }

    private fun prefersMetaTube(work: LibraryWork, match: MetaTubeMatch): Boolean {
        if (tmdbBinding(work) == null) return true
        val tmdbManual = hasManualTmdb(work)
        if (tmdbManual == match.automatic) return !match.automatic
        return work.metadata.priority(LibraryMetadataProvider.MetaTube) < work.metadata.priority(LibraryMetadataProvider.Tmdb) ||
            (!match.automatic && work.metadata.usesDefaults)
    }

    fun tmdbIdentity(work: LibraryWork): TmdbIdentity? = tmdbBinding(work)?.takeUnless {
        metaTubeBinding(work)?.let { match -> prefersMetaTube(work, match) } == true
    }

    fun artwork(work: LibraryWork): TmdbWorkArtwork =
        tmdbIdentity(work)?.let { tmdbArtwork[it.key] } ?: TmdbWorkArtwork()

    fun tmdbMatch(work: LibraryWork): TmdbWork? {
        val confirmed = tmdbIdentity(work) ?: return null
        return work.media.firstNotNullOfOrNull { tmdb[it.file.id]?.takeIf { data -> data.identity == confirmed } }
    }

    fun metaTubeMatch(work: LibraryWork) = metaTubeBinding(work)?.takeIf { prefersMetaTube(work, it) }

    fun metaTubePoster(work: LibraryWork) = metaTubeMatch(work)?.let {
        MetaTubePoster(owner, it.movie, metaTubeConfiguration)
    }

    fun displayTitle(work: LibraryWork) = metaTubeMatch(work)?.movie?.title
        ?: tmdbMatch(work)?.title?.takeUnless { work.media.any { item -> item.manual != null } } ?: work.title

    fun nsfwMetadata(work: LibraryWork): MetaTubeMatch? = metaTubeBinding(fullWork(work))

    private fun releaseYear(work: LibraryWork): Int? =
        tmdbMatch(work)?.year ?: metaTubeMatch(work)?.release?.take(4)?.toIntOrNull() ?: work.year

    private fun latestAddedFile(work: LibraryWork): CloudFile = work.media.maxWith(
        compareBy<ScreenMedia, Instant?>(nullsFirst(naturalOrder())) { it.file.createdAt },
    ).file

    fun sortedWorks(entries: List<LibraryWork>, sort: Pair<LibraryBrowseSort, Boolean>): List<LibraryWork> {
        val (field, descending) = sort
        val collation = Collator.getInstance(AppLanguages.locale)
        fun compareTitles(first: LibraryWork, second: LibraryWork) =
            collation.compare(displayTitle(first), displayTitle(second))
        fun <T : Comparable<T>> ordered(key: (LibraryWork) -> T?): List<LibraryWork> {
            val values = entries.associateWith(key)
            val comparator = if (descending) nullsLast(reverseOrder<T>()) else nullsLast(naturalOrder<T>())
            return entries.sortedWith(compareBy<LibraryWork, T?>(comparator) { values[it] }.thenComparator(::compareTitles))
        }
        return when (field) {
            LibraryBrowseSort.Added -> ordered { latestAddedFile(it).createdAt }
            LibraryBrowseSort.Released -> ordered(::releaseYear)
            LibraryBrowseSort.Rating -> ordered { tmdbMatch(it)?.score }
            LibraryBrowseSort.Actor -> ordered { nsfwMetadata(it)?.cast?.firstOrNull()?.let(collation::getCollationKey) }
            LibraryBrowseSort.Tag -> ordered { nsfwMetadata(it)?.genres?.map(collation::getCollationKey)?.minOrNull() }
            LibraryBrowseSort.Title -> entries.sortedWith { first, second ->
                if (descending) compareTitles(second, first) else compareTitles(first, second)
            }
        }
    }

    fun browseSections(entries: List<LibraryWork>, presentation: LibraryBrowsePresentation): List<LibraryBrowseSection> {
        val sorted = sortedWorks(entries, presentation.sort to presentation.descending)
        return when (presentation.grouping) {
            LibraryBrowseGrouping.None -> listOf(LibraryBrowseSection(null, null, sorted))
            LibraryBrowseGrouping.Released -> sorted.groupBy(::releaseYear).entries
                .sortedWith(compareBy(nullsLast(reverseOrder<Int>())) { it.key })
                .map { (year, works) ->
                    LibraryBrowseSection("released:$year", year?.toString() ?: appString(R.string.library_group_unknown_year), works)
                }
            LibraryBrowseGrouping.Added -> addedSections(sorted)
            LibraryBrowseGrouping.Actor -> namedSections(sorted, "actor", R.string.library_group_unknown_actor, MetaTubeMatch::cast)
            LibraryBrowseGrouping.Tag -> namedSections(sorted, "tag", R.string.library_group_unknown_tag, MetaTubeMatch::genres)
        }
    }

    private fun addedSections(works: List<LibraryWork>): List<LibraryBrowseSection> {
        val byLatestFile = works.associateBy(::latestAddedFile)
        return DrivePresentation(grouping = DriveGrouping.Created).sections(byLatestFile.keys.toList()).map { section ->
            LibraryBrowseSection("added:${section.label}", section.label, section.entries.map(byLatestFile::getValue))
        }
    }

    private fun namedSections(
        works: List<LibraryWork>, key: String, missingLabel: Int, field: (MetaTubeMatch) -> List<String>,
    ): List<LibraryBrowseSection> {
        val labels = mutableMapOf<String?, String>()
        val grouped = mutableMapOf<String?, MutableList<LibraryWork>>()
        works.forEach { work ->
            val names = nsfwMetadata(work)?.let(field).orEmpty()
                .map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase(Locale.ROOT) }
            if (names.isEmpty()) grouped.getOrPut(null, ::mutableListOf).add(work)
            names.forEach { name ->
                val id = name.lowercase(Locale.ROOT)
                labels.putIfAbsent(id, name)
                grouped.getOrPut(id, ::mutableListOf).add(work)
            }
        }
        val collation = Collator.getInstance(AppLanguages.locale)
        return grouped.keys.sortedWith(compareBy(nullsLast(naturalOrder())) { id -> labels[id]?.let(collation::getCollationKey) })
            .map { id ->
                LibraryBrowseSection(id?.let { "$key:value:$it" } ?: "$key:missing",
                    labels[id] ?: appString(missingLabel), grouped.getValue(id))
            }
    }
}

internal data class LibrarySlot(val part: ScreenPart?, val versions: List<ScreenMedia>)
internal data class LibrarySeason(val number: Int?, val slots: List<LibrarySlot>)

internal fun libraryWatchEvidence(
    cloud: List<WatchRecord>,
    legacy: Map<String, WatchRecord>,
    queue: VideoQueue?,
): Pair<Map<String, WatchRecord>, Set<String>> {
    val history = cloud.associateBy(WatchRecord::fileId).toMutableMap()
    legacy.forEach { (id, record) ->
        val cloudRecord = history[id]
        val localTime = record.updatedAt?.cloudInstant()
        val cloudTime = cloudRecord?.updatedAt?.cloudInstant()
        if (cloudRecord?.positionMs == null || localTime != null && cloudTime != null && localTime > cloudTime) {
            history[id] = record
        }
    }
    if (queue == null || queue.position <= 0 && !queue.ended) return history to emptySet()
    val remote = history[queue.current]
    val localTime = queue.progressAt?.let(java.time.Instant::ofEpochMilli)
    val remoteTime = remote?.updatedAt?.cloudInstant()
    val useQueue = remote?.positionMs == null ||
        localTime != null && (remoteTime == null || localTime >= remoteTime) ||
        localTime == null && remoteTime == null
    if (!useQueue) return history to emptySet()
    val position = if (queue.ended) queue.duration ?: queue.position else queue.position
    history[queue.current] = WatchRecord(null, queue.current, queue.currentVideo.title, position, queue.duration, localTime?.toString())
    return history to if (queue.ended) setOf(queue.current) else emptySet()
}

internal fun LibraryAccount.works(overrides: Map<String, ScreenBinding>): List<LibraryWork> {
    val catalog = ScreenCatalog(sources.flatMap { it.files.orEmpty() }, overrides)
    val metadata = metadataByFile()
    return catalog.media.groupBy { item ->
        (item.binding?.key?.work ?: item.file.id) to metadata.getValue(item.file.id)
    }.map { (key, media) ->
        val representative = media.firstOrNull { it.manual != null } ?: media.first()
        val known = representative.binding
        val kinds = media.map { (it.binding?.part ?: it.parsed.part)?.kind }.toSet()
        val category = when {
            ScreenKind.Ova in kinds || ScreenKind.Oad in kinds -> LibraryCategory.Anime
            ScreenKind.Episode in kinds || ScreenKind.Special in kinds -> LibraryCategory.Series
            ScreenKind.Film in kinds -> LibraryCategory.Films
            else -> LibraryCategory.Unclassified
        }
        LibraryWork(known?.title ?: representative.parsed.title, if (known != null) known.year else representative.parsed.year,
            category, media, key.second)
    }.sortedWith(compareBy { screenTitleKey(it.title) })
}

private data class LibraryMetadataOrigin(val sourceId: String, val policy: LibraryMetadataPolicy, val distance: Int)

internal fun LibraryAccount.metadataByFile(): Map<String, LibraryMetadataPolicy> {
    val registered = sources.associateBy { it.folder.id }
    val candidates = mutableMapOf<String, MutableSet<LibraryMetadataOrigin>>()
    for (source in sources) {
        val visited = mutableMapOf<String?, LibraryMetadataOrigin>()
        for (file in source.files.orEmpty()) {
            val origin = visited.getOrPut(file.parentId) { source.metadataOrigin(file.parentId, registered) }
            candidates.getOrPut(file.id) { mutableSetOf() }.add(origin)
        }
    }
    return candidates.mapValues { (_, origins) ->
        origins.singleOrNull()?.let { return@mapValues it.policy }
        val nearestDistance = origins.minOf(LibraryMetadataOrigin::distance)
        val nearest = origins.filter { it.distance == nearestDistance }
        val best = nearest.minWith(compareBy(
            { it.policy.sourceIds?.size ?: Int.MAX_VALUE },
            { it.policy.automatic },
            LibraryMetadataOrigin::sourceId,
        )).policy
        // Legacy or conflicting snapshots may leave two possible roots. Wait for a scan before automatic lookup.
        if (nearest.any { it.policy != best }) best.copy(automatic = false) else best
    }
}

private fun LibrarySource.metadataOrigin(
    immediateParent: String?, registered: Map<String, LibrarySource>,
): LibraryMetadataOrigin {
    var parent = immediateParent
    var distance = 0
    while (parent != null && distance <= folderParents.size) {
        registered[parent]?.let { return LibraryMetadataOrigin(it.folder.id, it.metadata, distance) }
        parent = folderParents[parent]
        distance++
    }
    return LibraryMetadataOrigin(folder.id, metadata, Int.MAX_VALUE)
}
