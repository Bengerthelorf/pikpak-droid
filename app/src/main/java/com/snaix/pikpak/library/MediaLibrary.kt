package com.snaix.pikpak.library

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.DriveGrouping
import com.snaix.pikpak.drive.DrivePresentation
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.cache.LibraryDatabase
import com.snaix.pikpak.library.cache.LibraryRecords
import com.snaix.pikpak.library.metadata.LibraryMetadataPolicy
import com.snaix.pikpak.library.metadata.LibraryMetadataProvider
import com.snaix.pikpak.library.metadata.MetaTubePoster
import com.snaix.pikpak.library.metadata.ThePornDbPoster
import com.snaix.pikpak.library.metatube.MetaTubeMatch
import com.snaix.pikpak.library.metatube.metaTubeNumber
import com.snaix.pikpak.library.metatube.metaTubeNumberInFilename
import com.snaix.pikpak.library.metatube.sameMetaTubeNumber
import com.snaix.pikpak.library.theporndb.ThePornDbMatch
import com.snaix.pikpak.library.ui.NameIndex
import com.snaix.pikpak.library.tmdb.TmdbIdentity
import com.snaix.pikpak.library.tmdb.TmdbKind
import com.snaix.pikpak.library.tmdb.TmdbWork
import com.snaix.pikpak.library.tmdb.TmdbWorkArtwork
import com.snaix.pikpak.player.VideoQueue
import com.snaix.pikpak.player.WatchRecord
import com.snaix.pikpak.settings.AppLanguages
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.transfer.allows
import com.snaix.pikpak.workspace.*
import java.io.File
import java.io.FileNotFoundException
import java.text.Collator
import java.time.Instant
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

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
    val excludedFolderIds: Set<String> = emptySet(),
    val indexRevision: String? = null,
    val otherParents: Map<String,String> = emptyMap(),
)

internal fun LibrarySource.withoutExcludedSubtrees(): LibrarySource {
    if (excludedFolderIds.isEmpty()) return this
    val children = folderParents.entries.groupBy({ it.value }, { it.key })
    val blocked = excludedFolderIds.toMutableSet()
    val pending = ArrayDeque(excludedFolderIds)
    while (pending.isNotEmpty()) {
        for (child in children[pending.removeFirst()].orEmpty()) {
            if (blocked.add(child)) pending.addLast(child)
        }
    }
    return copy(files = files?.filterNot { it.parentId in blocked },
        folderParents = folderParents.filterKeys { it !in blocked })
}

internal data class LibrarySnapshot(
    val folder: Folder,
    val files: List<CloudFile>,
    val folderParents: Map<String, String> = emptyMap(),
    val indexRevision: String? = null,
    val otherParents: Map<String,String> = emptyMap(),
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

    private val db = LibraryDatabase.get(context)
    private fun rows(owner: String) = db.records(owner,"library") { rows ->
        val legacy = readStored(owner) ?: return@records emptyList()
        rows.update(LibraryAccount(),legacy)
        check(rows.load() == legacy)
        listOf(file(owner).baseFile)
    }

    fun read(owner: String): LibraryAccount = synchronized(lock) {
        val rows = rows(owner)
        cached?.takeIf { it.first === db && it.second == owner }?.third
            ?: rows.load().also { cached = Triple(db,owner,it) }
    }

    private fun readStored(owner: String): LibraryAccount? {
        val source = try {
            JSONObject(file(owner).readFully().decodeToString())
        } catch (error: FileNotFoundException) {
            if (file(owner).baseFile.exists()) throw error
            return null
        }
        val version = source.getInt("version")
        check(version in 1..2 && source.getString("owner") == owner)
        val videos = source.optJSONArray("videos")?.let { records ->
            List(records.length()) { records.getJSONArray(it).libraryFile() }
        }.orEmpty()
        val sources = source.getJSONArray("sources").objects().map { row ->
            val parents = row.optJSONObject("folderParents")?.let { tree ->
                tree.keys().asSequence().associateWith(tree::getString)
            }.orEmpty()
            val files = if (version == 1) row.optJSONArray("files")?.objects()?.map(CloudFile::from)
                else row.optJSONArray("fileRefs")?.let { refs -> List(refs.length()) { videos[refs.getInt(it)] } }
            val excluded = row.optJSONArray("excluded")?.let { list -> List(list.length(), list::getString).toSet() }.orEmpty()
            LibrarySource(Folder(row.getString("id"), row.getString("name")), row.getString("revision"),
                row.getBoolean("follow"), row.getBoolean("baseline"), files,
                LibraryMetadataPolicy.from(row.optJSONObject("metadata")), parents, excluded)
        }
        val annotations = source.getJSONObject("annotations")
        return LibraryAccount(sources, annotations.keys().asSequence().associateWith { id ->
            val metadata = annotations.getJSONObject(id)
            MediaAnnotation(metadata.stringOrNull("label")?.let(MediaLabel::valueOf), metadata.optString("note"))
        }, source.getJSONArray("seen").let { ids -> (0 until ids.length()).mapTo(mutableSetOf(), ids::getString) })
    }

    fun edit(owner: String, notifyPersonal: Boolean = true, change: (LibraryAccount) -> LibraryAccount): LibraryAccount = synchronized(lock) {
        val current = read(owner)
        change(current).also { next ->
            if (next != current) {
                rows(owner).edit { update(current,next) }
                cached = Triple(db,owner,next)
                if (notifyPersonal) {
                    if (current.sources != next.sources) PersonalChanges.notify(owner, "media-library/roots")
                    if (current.annotations != next.annotations) PersonalChanges.notify(owner, "drive/file-annotations")
                }
            }
        }
    }

    fun apply(owner: String, expected: List<LibrarySource>, snapshots: Map<String, LibrarySnapshot>): List<LibraryNotice> {
        require(expected.isNotEmpty() && expected.map { it.folder.id }.toSet() == snapshots.keys)
        val notices = mutableListOf<LibraryNotice>()
        edit(owner, notifyPersonal = false) { previous ->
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
                    folderParents = snapshot.folderParents,indexRevision = snapshot.indexRevision,otherParents = snapshot.otherParents)
            }
            previous.copy(sources = sources, seen = seen)
        }
        return notices
    }

    fun clear(owner: String) = synchronized(lock) {
        file(owner).delete()
        db.clear("sync", owner)
        db.clear("library",owner)
        db.clear("groups",owner)
        cached = null
    }

    fun clearSnapshots(owner: String) = synchronized(lock) {
        db.clear("groups",owner)
        clearSourceSnapshots(owner)
    }

    private fun clearSourceSnapshots(owner: String) = edit(owner, notifyPersonal = false) { stored ->
        stored.copy(sources = stored.sources.map { source ->
            if (source.files == null && source.folderParents.isEmpty()) source
            else source.copy(files = null, folderParents = emptyMap(), indexRevision = null, otherParents = emptyMap(), revision = UUID.randomUUID().toString())
        })
    }

    private fun LibraryRecords.load(): LibraryAccount {
        val videos = texts("video").mapValues { JSONArray(it.value).libraryFile() }
        val sources = texts("source").values.map(::JSONObject).sortedBy { it.getInt("position") }.map { row ->
            val id = row.getString("id")
            val tree = row.getJSONObject("parents")
            LibrarySource(Folder(id,row.getString("name")),row.getString("revision"),row.getBoolean("follow"),
                row.getBoolean("baseline"), if (!row.getBoolean("indexed")) null else
                    texts("members/$id").entries.sortedBy { it.value.toInt() }.map { videos.getValue(it.key) },
                LibraryMetadataPolicy.from(row.optJSONObject("metadata")),
                tree.keys().asSequence().associateWith(tree::getString),
                row.getJSONArray("excluded").let { list -> List(list.length(),list::getString).toSet() },
                row.stringOrNull("cursor"),texts("other/$id"))
        }
        return LibraryAccount(sources,texts("note").mapValues { (_,body) ->
            val note = JSONObject(body)
            MediaAnnotation(note.stringOrNull("label")?.let(MediaLabel::valueOf),note.optString("note"))
        },texts("seen").keys)
    }

    // Overlapping roots may hold different revisions of the same file while one is incomplete.
    private fun LibraryAccount.sourceRecords() = buildMap<Pair<String,String>,String> {
        sources.forEachIndexed { position, source ->
            val id = source.folder.id
            put("source" to id,JSONObject().put("position",position).put("id",id).put("name",source.folder.name)
                .put("follow",source.follow).put("baseline",source.baseline).put("revision",source.revision)
                .put("cursor",source.indexRevision).put("indexed",source.files != null).put("metadata",source.metadata.json())
                .put("parents",JSONObject(source.folderParents)).put("excluded",JSONArray(source.excludedFolderIds.sorted())).toString())
            source.otherParents.forEach { (file,parent) -> put("other/$id" to file,parent) }
            source.files?.forEachIndexed { index, video ->
                val body = video.libraryRecord().toString()
                val key = digestKey(body)
                put("video" to key,body)
                put("members/$id" to key,index.toString())
            }
        }
    }

    private fun LibraryRecords.update(before: LibraryAccount, after: LibraryAccount) {
        for ((id, note) in after.annotations) {
            if (before.annotations[id] != note) {
                put("note", id, JSONObject().put("label", note.label?.name).put("note", note.note))
            }
        }
        for (id in before.annotations.keys - after.annotations.keys) remove("note", id)
        if (before.seen != after.seen) {
            for (id in after.seen - before.seen) putText("seen", id, "1")
            for (id in before.seen - after.seen) remove("seen", id)
        }
        // A note or watch-state change must never re-encode the entire video collection.
        if (before.sources == after.sources) return
        val old = before.sourceRecords()
        val next = after.sourceRecords()
        for ((key,value) in next) if (old[key] != value) putText(key.first,key.second,value)
        for ((section,id) in old.keys - next.keys) remove(section,id)
    }

    companion object {
        private val lock = Any()
        private var cached: Triple<LibraryDatabase,String,LibraryAccount>? = null
    }
}

internal fun CloudFile.libraryRecord() = JSONArray().put(id).put(name).put(parentId ?: JSONObject.NULL)
    .put(fileSize?.toString() ?: JSONObject.NULL).put(created).put(modified).put(starred)
    .put(thumbnail?.toString() ?: JSONObject.NULL).put(bytes).put(folder)

internal fun JSONArray.libraryFile() = CloudFile(
    id = getString(0), name = getString(1), parentId = if (isNull(2)) null else getString(2),
    fileSize = if (isNull(3)) null else getString(3).toULong(), created = getString(4), modified = getString(5),
    starred = getBoolean(6), thumbnail = if (isNull(7)) null else httpsUri(getString(7)),
    bytes = getLong(8), folder = getBoolean(9),
)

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

internal data class LibraryBrowseSection(
    val key: String?, val label: String?, val works: List<LibraryWork>, val indexLabel: String? = null,
)

internal data class LibraryNsfwBinding(val number: String, val automatic: Boolean)

internal fun matchesLibraryNsfwBindings(metaTube: LibraryNsfwBinding?, thePornDb: LibraryNsfwBinding?,
                                        number: () -> String?): Boolean {
    if (metaTube?.automatic == false) return true
    if (metaTube == null && thePornDb == null) return false
    val code = number() ?: return false
    return metaTube?.let { sameMetaTubeNumber(it.number, code) } == true ||
        thePornDb?.let { sameMetaTubeNumber(it.number, code) } == true
}

internal interface AdultLibraryMetadata {
    val number: String
    val title: String
    val summary: String
    val release: String
    val duration: Int?
    val studio: String
    val cast: List<String>
    val genres: List<String>
}

internal data class LibraryNsfwFilter(
    val actor: String? = null,
    val tags: Set<String> = emptySet(),
    val requireAll: Boolean = false,
) {
    val active get() = actor != null || tags.isNotEmpty()

    fun matches(hasActor: (String) -> Boolean, hasTag: (String) -> Boolean) =
        (actor == null || hasActor(actor)) && (tags.isEmpty() ||
            if (requireAll) tags.all(hasTag) else tags.any(hasTag))

    fun matches(match: AdultLibraryMetadata?) = matches(
        { name -> match?.cast?.any { it.trim().equals(name, true) } == true },
        { tag -> match?.genres?.any { it.trim().equals(tag, true) } == true },
    )
}

internal data class LibraryWork(
    val title: String,
    val year: Int?,
    val category: LibraryCategory,
    val media: List<ScreenMedia>,
    val metadata: LibraryMetadataPolicy = LibraryMetadataPolicy(),
) {
    val local = media.firstNotNullOfOrNull { it.manual?.local }
    val detectedNumber by lazy(LazyThreadSafetyMode.PUBLICATION) {
        media.mapNotNull { filmNumber(it.file.name) }.distinct().singleOrNull()
    }
    // A date or episode-like phrase in a standalone catalogue title can look like a series.
    // Only override that guess for a single numbered file in an explicitly adult-only folder.
    val metaTubeEligible get() = (category != LibraryCategory.Series && category != LibraryCategory.Anime) ||
        (metadata.isAdultOnly && media.size == 1 && detectedNumber != null)

    val seasons = media.groupBy { it.binding?.key?.part ?: it.parsed.part }.map { (part, versions) -> LibrarySlot(part, versions) }
        .sortedWith(compareBy({ it.part?.season ?: -1 }, { it.part?.episode ?: -1 }, { it.part?.kind?.ordinal ?: -1 }))
        .groupBy { slot -> slot.part?.season ?: 1.takeIf { slot.part?.kind == ScreenKind.Episode } }
        .map { (number, slots) -> LibrarySeason(number, slots) }
        .sortedBy { it.number?.takeIf { number -> number > 0 } ?: Int.MAX_VALUE }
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
    val incompleteSourceIds: Set<String> = emptySet(),
    val tmdbCheckedSeriesFiles: Set<String> = emptySet(),
    val thePornDb: Map<String, ThePornDbMatch> = emptyMap(),
    val thePornDbConfiguration: Int = 0,
    val thePornDbNsfwBindings: Map<String, LibraryNsfwBinding> = emptyMap(),
    val categoryOverrides: Map<String, LibraryCategory> = emptyMap(),
) {
    internal var contentRevision = -1L
    internal var shelves: LibraryShelves? = null

    private val byFileId = buildMap {
        works.forEach { work -> work.media.forEach { item -> putIfAbsent(item.file.id, work) } }
    }

    fun workContaining(id: String) = byFileId[id]

    private fun fullWork(work: LibraryWork): LibraryWork =
        work.media.firstOrNull()?.let { workContaining(it.file.id) } ?: work

    fun isNsfw(file: CloudFile): Boolean = workContaining(file.id)?.let(::isNsfw) ?: hasNsfwBinding(file)

    // Keep potentially sensitive files out of automatic previews even while they are unclassified.
    fun isNsfw(work: LibraryWork): Boolean {
        val full = fullWork(work)
        if (full.local?.category == LibraryCategory.Nsfw || full.metadata.isAdultOnly) return true
        return full.media.any { item -> hasNsfwBinding(item.file, sharedNumber = full::metaTubeNumber) }
    }

    private fun hasNsfwBinding(
        file: CloudFile,
        policy: LibraryMetadataPolicy? = null,
        sharedNumber: () -> String? = { null },
    ): Boolean {
        val meta = nsfwBindings[file.id] ?: metaTube[file.id]?.let { LibraryNsfwBinding(it.number, it.automatic) }
        val tpdb = thePornDbNsfwBindings[file.id] ?: thePornDb[file.id]?.let { LibraryNsfwBinding(it.number, true) }
        val allowedMeta = meta?.takeIf { policy?.allows(LibraryMetadataProvider.MetaTube) != false }
        val allowedTpdb = tpdb?.takeIf { policy == null || LibraryMetadataProvider.ThePornDb.id in policy.effectiveSourceIds }
        return matchesLibraryNsfwBindings(allowedMeta, allowedTpdb) { metaTubeNumberInFilename(file.name) ?: sharedNumber() }
    }

    fun categoryOf(work: LibraryWork): LibraryCategory {
        val full = fullWork(work)
        full.local?.let { return it.category }
        if (adultMetadata(full) != null) return LibraryCategory.Nsfw
        return when (val identity = tmdbBinding(full)) {
            null -> {
                val confirmed = full.metaTubeEligible && full.media.any {
                    hasNsfwBinding(it.file, full.metadata, full::metaTubeNumber)
                }
                if (confirmed) LibraryCategory.Nsfw else LibraryCategory.Unclassified
            }
            else -> categoryOverrides[identity.key] ?: automaticCategory(full, identity)
        }
    }

    fun automaticCategory(work: LibraryWork, identity: TmdbIdentity): LibraryCategory =
        tmdbMatch(work, identity)?.shelfCategory ?: when {
            identity.kind == TmdbKind.Movie -> LibraryCategory.Films
            work.category == LibraryCategory.Anime -> LibraryCategory.Anime
            else -> LibraryCategory.Series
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
        if (matches.isEmpty()) return null
        val manual = matches.filterNot(MetaTubeMatch::automatic)
        val eligible = manual.ifEmpty {
            val number = work.metaTubeNumber() ?: return null
            matches.filter { sameMetaTubeNumber(it.movie.number, number) }
        }
        if (manual.isNotEmpty() && manual.distinctBy { it.movie.provider to it.movie.id }.size > 1) return null
        return eligible.minByOrNull { if (it.needsDetails) 1 else 0 }
    }

    fun thePornDbBinding(work: LibraryWork): ThePornDbMatch? {
        if (!work.metaTubeEligible || LibraryMetadataProvider.ThePornDb.id !in work.metadata.effectiveSourceIds) return null
        val matches = work.media.mapNotNull { thePornDb[it.file.id] }
        if (matches.isEmpty()) return null
        val number = work.metaTubeNumber() ?: return null
        return matches.firstOrNull { sameMetaTubeNumber(it.number, number) }
    }

    private fun prefersMetaTube(work: LibraryWork, match: MetaTubeMatch): Boolean {
        if (tmdbBinding(work) == null) return true
        val tmdbManual = hasManualTmdb(work)
        if (tmdbManual == match.automatic) return !match.automatic
        return work.metadata.priority(LibraryMetadataProvider.MetaTube) < work.metadata.priority(LibraryMetadataProvider.Tmdb) ||
            (!match.automatic && work.metadata.usesDefaults)
    }

    private fun preferredAdultMetadata(work: LibraryWork): AdultLibraryMetadata? {
        val metaTube = metaTubeBinding(work)
        val thePornDb = thePornDbBinding(work)
        if (metaTube != null && (thePornDb == null || !metaTube.automatic ||
            work.metadata.priority(LibraryMetadataProvider.MetaTube) < work.metadata.priority(LibraryMetadataProvider.ThePornDb))) {
            return metaTube
        }
        return thePornDb
    }

    // Resolve once on the snapshot builder thread. Filtered editions can have different bindings.
    private val resolved = java.util.IdentityHashMap<LibraryWork, AdultLibraryMetadata?>().apply {
        works.forEach { put(it, resolveAdult(it)) }
    }

    fun adultMetadata(work: LibraryWork): AdultLibraryMetadata? =
        if (resolved.containsKey(work)) resolved[work] else resolveAdult(work)

    private fun resolveAdult(work: LibraryWork): AdultLibraryMetadata? = if (work.local != null) {
        work.local.takeIf { it.category == LibraryCategory.Nsfw }
    } else when (val match = preferredAdultMetadata(work)) {
        is MetaTubeMatch -> match.takeIf { prefersMetaTube(work, it) }
        is ThePornDbMatch -> match.takeIf {
            tmdbBinding(work) == null || !hasManualTmdb(work) &&
                work.metadata.priority(LibraryMetadataProvider.ThePornDb) < work.metadata.priority(LibraryMetadataProvider.Tmdb)
        }
        else -> null
    }

    fun tmdbIdentity(work: LibraryWork): TmdbIdentity? = tmdbBinding(work)?.takeIf { work.local == null && adultMetadata(work) == null }

    fun artwork(work: LibraryWork): TmdbWorkArtwork =
        tmdbIdentity(work)?.let { tmdbArtwork[it.key] } ?: TmdbWorkArtwork()

    fun tmdbMatch(work: LibraryWork): TmdbWork? = tmdbIdentity(work)?.let { tmdbMatch(work, it) }

    private fun tmdbMatch(work: LibraryWork, identity: TmdbIdentity): TmdbWork? =
        work.media.firstNotNullOfOrNull { tmdb[it.file.id]?.takeIf { data -> data.identity == identity } }

    fun metaTubeMatch(work: LibraryWork) = adultMetadata(work) as? MetaTubeMatch

    fun thePornDbMatch(work: LibraryWork) = adultMetadata(work) as? ThePornDbMatch

    fun metaTubePoster(work: LibraryWork) = metaTubeMatch(work)?.let {
        MetaTubePoster(owner, it.movie, metaTubeConfiguration)
    }

    fun thePornDbPoster(work: LibraryWork) = thePornDbMatch(work)?.let { match ->
        match.posterUrl?.let { ThePornDbPoster(owner, match.id, it, thePornDbConfiguration) }
    }

    fun stills(work: LibraryWork): List<com.snaix.pikpak.library.metadata.AdultPoster> =
        when (val value = adultMetadata(work)) {
            is MetaTubeMatch -> value.stills.map { MetaTubePoster(owner, value.movie, metaTubeConfiguration, it) }
            is ThePornDbMatch -> value.stills.map { ThePornDbPoster(owner, value.id, it, thePornDbConfiguration) }
            else -> emptyList()
        }

    fun displayTitle(work: LibraryWork) = work.local?.title ?: adultMetadata(work)?.title
        ?: tmdbMatch(work)?.title?.takeUnless { work.media.any { item -> item.manual != null } } ?: work.title

    fun genres(work: LibraryWork) = work.local?.genres ?: tmdbMatch(work)?.genres.orEmpty()

    fun nsfwMetadata(work: LibraryWork): AdultLibraryMetadata? = adultMetadata(fullWork(work))

    private fun releaseYear(work: LibraryWork): Int? =
        tmdbMatch(work)?.year ?: adultMetadata(work)?.release?.take(4)?.toIntOrNull() ?: work.year

    private fun latestAddedFile(work: LibraryWork): CloudFile = work.media.maxWith(
        compareBy<ScreenMedia, Instant?>(nullsFirst(naturalOrder())) { it.file.createdAt },
    ).file

    fun sortedWorks(entries: List<LibraryWork>, sort: Pair<LibraryBrowseSort, Boolean>): List<LibraryWork> {
        val (field, descending) = sort
        val collation = Collator.getInstance(AppLanguages.locale)
        fun compareTitles(first: LibraryWork, second: LibraryWork) =
            collation.compare(displayTitle(first), displayTitle(second))
        fun <T : Comparable<T>> ordered(key: (LibraryWork) -> T?): List<LibraryWork> {
            val values = entries.associateWithTo(java.util.IdentityHashMap(), key)
            val comparator = if (descending) nullsLast(reverseOrder<T>()) else nullsLast(naturalOrder<T>())
            return entries.sortedWith(compareBy<LibraryWork, T?>(comparator) { values[it] }.thenComparator(::compareTitles))
        }
        return when (field) {
            LibraryBrowseSort.Added -> ordered { latestAddedFile(it).createdAt }
            LibraryBrowseSort.Released -> ordered(::releaseYear)
            LibraryBrowseSort.Rating -> ordered { tmdbMatch(it)?.score }
            LibraryBrowseSort.Actor -> ordered { nsfwMetadata(it)?.cast?.firstOrNull()?.let(collation::getCollationKey) }
            LibraryBrowseSort.Tag -> ordered { nsfwMetadata(it)?.genres?.map(collation::getCollationKey)?.minOrNull() }
            LibraryBrowseSort.Title -> {
                val order = NameIndex.current().comparator
                val names = entries.associateWithTo(java.util.IdentityHashMap(), ::displayTitle)
                entries.sortedWith(compareBy(if (descending) order.reversed() else order) { names.getValue(it) })
            }
        }
    }

    // A section provides a jump target without inserting a title row between poster tiles.
    fun titleSections(entries: List<LibraryWork>, descending: Boolean): List<LibraryBrowseSection> {
        val index = NameIndex.current()
        return sortedWorks(entries, LibraryBrowseSort.Title to descending)
            .groupBy { index.label(displayTitle(it)) }
            .map { (label, works) -> LibraryBrowseSection("title:$label", null, works, label) }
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
            LibraryBrowseGrouping.Actor -> namedSections(sorted, "actor", R.string.library_group_unknown_actor, AdultLibraryMetadata::cast)
            LibraryBrowseGrouping.Tag -> namedSections(sorted, "tag", R.string.library_group_unknown_tag, AdultLibraryMetadata::genres)
        }
    }

    private fun addedSections(works: List<LibraryWork>): List<LibraryBrowseSection> {
        val byLatestFile = works.associateBy(::latestAddedFile)
        return DrivePresentation(grouping = DriveGrouping.Created).sections(byLatestFile.keys.toList()).map { section ->
            LibraryBrowseSection("added:${section.label}", section.label, section.entries.map(byLatestFile::getValue))
        }
    }

    private fun namedSections(
        works: List<LibraryWork>, key: String, missingLabel: Int, field: (AdultLibraryMetadata) -> List<String>,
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
        val order = NameIndex.current().comparator
        return grouped.keys.sortedWith(compareBy(nullsLast(order)) { id -> labels[id] })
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

internal fun LibraryAccount.works(
    overrides: Map<String, ScreenBinding>,
    tmdbLinks: Map<String, TmdbIdentity> = emptyMap(),
    parse: (String) -> ScreenTitle = ::parseScreenTitle,
): List<LibraryWork> {
    val media = sources.asSequence().flatMap { it.files.orEmpty() }.filter { it.category == FileCategory.Video }
        .distinctBy(CloudFile::id).map { ScreenMedia(it,parse(it.name),overrides[it.id]) }.toList()
    return groupLibraryMedia(media, metadataByFile(), directoryParents(), tmdbLinks)
}

internal fun LibraryAccount.directoryParents() = buildMap<String, String?> {
        for (source in sources) for ((id, parent) in source.folderParents) {
            if (!containsKey(id)) put(id, parent)
            else if (get(id) != parent) put(id, null)
        }
    }

internal fun groupLibraryMedia(
    media: List<ScreenMedia>,
    metadata: Map<String, LibraryMetadataPolicy>,
    directoryParents: Map<String, String?>,
    tmdbLinks: Map<String, TmdbIdentity>,
): List<LibraryWork> {
    val specials = media.mapNotNull { item ->
        item.binding?.takeIf { item.manual == null && it.part.season == 0 && it.part.kind == ScreenKind.Special }
            ?.key?.work?.let { it to metadata.getValue(item.file.id) }
    }.toSet()
    val works = media.withFilmEditionTitles(metadata, tmdbLinks).map { item ->
        val part = item.parsed.part
        val suggested = item.suggested
        if (item.manual == null && !item.parsed.confident && part?.kind == ScreenKind.Special && part.episode == null &&
            suggested != null && (suggested.key.work to metadata.getValue(item.file.id)) in specials) {
            item.copy(parsed = item.parsed.copy(part = part.copy(season = 0), confident = true))
        } else item
    }.groupBy { item ->
        (item.binding?.key?.work ?: item.file.id) to metadata.getValue(item.file.id)
    }.map { (key, media) ->
        val representative = media.firstOrNull { it.manual != null } ?: media.first()
        val known = representative.binding
        val parts = media.mapNotNull { it.binding?.part ?: it.parsed.part }
        val kinds = parts.mapTo(mutableSetOf(), ScreenPart::kind)
        val category = when {
            ScreenKind.Ova in kinds || ScreenKind.Oad in kinds -> LibraryCategory.Anime
            ScreenKind.Episode in kinds || ScreenKind.Special in kinds || parts.any(ScreenPart::hasEpisodeRange) -> LibraryCategory.Series
            ScreenKind.Film in kinds -> LibraryCategory.Films
            else -> LibraryCategory.Unclassified
        }
        LibraryWork(known?.title ?: representative.parsed.title, if (known != null) known.year else representative.parsed.year,
            category, media, key.second)
    }
    return works.mergeSiblingSeasons(directoryParents, tmdbLinks).mergeConfirmedSeries(tmdbLinks).mergeFilmEditions(tmdbLinks)
        .map { screenTitleKey(it.title) to it }.sortedBy { it.first }.map { it.second }
}

private fun List<ScreenMedia>.withFilmEditionTitles(
    metadata: Map<String, LibraryMetadataPolicy>,
    links: Map<String, TmdbIdentity>,
): List<ScreenMedia> {
    val editions = mapNotNull { item ->
        if (item.manual != null || !metadata.getValue(item.file.id).allows(LibraryMetadataProvider.Tmdb)) return@mapNotNull null
        val title = item.parsed.filmEditionTitle() ?: return@mapNotNull null
        item.file.id to item.copy(parsed = title)
    }.toMap()
    if (editions.isEmpty()) return this
    val normalized = map { editions[it.file.id] ?: it }
    if (links.isEmpty()) return normalized
    val confirmations = normalized.mapNotNull { item ->
        val identity = links[item.file.id] ?: return@mapNotNull null
        val key = item.binding?.key?.work ?: return@mapNotNull null
        (key to metadata.getValue(item.file.id)) to identity
    }.groupBy({ it.first }, { it.second })
    return mapIndexed { index, original ->
        val item = normalized[index]
        if (item === original) return@mapIndexed original
        val key = item.binding?.key?.work ?: return@mapIndexed item
        val known = confirmations[key to metadata.getValue(item.file.id)].orEmpty().distinct()
        if (known.size > 1 || known.any { it.kind != TmdbKind.Movie }) original else item
    }
}

private data class LibrarySeasonFolderKey(
    val parent: String,
    val title: String,
    val year: Int?,
    val policy: LibraryMetadataPolicy,
)

private fun List<LibraryWork>.mergeSiblingSeasons(
    directoryParents: Map<String, String?>,
    tmdbLinks: Map<String, TmdbIdentity>,
): List<LibraryWork> {
    val groups = groupBy { work ->
        if (!work.isSeries || work.media.any { it.manual != null || !it.parsed.confident } ||
            work.seasons.any { it.number == null } || work.media.none { it.parsed.part?.season != null }) {
            return@groupBy null
        }
        val parent = work.media.map { it.file.parentId }.distinct().singleOrNull()
            ?.let(directoryParents::get)?.takeIf(String::isNotBlank) ?: return@groupBy null
        LibrarySeasonFolderKey(parent, screenTitleKey(work.title), work.year, work.metadata)
    }
    return groups.flatMap { (key, works) ->
        if (key == null || works.size < 2) return@flatMap works
        val seasons = works.flatMap { it.seasons }.map { it.number }
        val linked = works.flatMap { it.linkedIdentities(tmdbLinks) }.distinct()
        if (seasons.distinct().size != seasons.size || linked.size > 1 || linked.any { it.kind != TmdbKind.Tv }) works
        else listOf(works.asSeries())
    }
}

private fun List<LibraryWork>.mergeConfirmedSeries(tmdbLinks: Map<String, TmdbIdentity>): List<LibraryWork> {
    if (tmdbLinks.isEmpty()) return this
    val groups = groupBy { work ->
        if (!work.isSeries || !work.metadata.allows(LibraryMetadataProvider.Tmdb) ||
            work.media.any { it.manual?.partition == ScreenMedia.partition(null, it.file.id) }) {
            return@groupBy null
        }
        work.linkedIdentities(tmdbLinks).singleOrNull()?.takeIf { it.kind == TmdbKind.Tv }?.let { it to work.metadata }
    }
    return groups.flatMap { (key, works) ->
        if (key == null || works.size == 1) works else listOf(works.asSeries())
    }
}

private val LibraryWork.isSeries get() = category == LibraryCategory.Series || category == LibraryCategory.Anime

private fun LibraryWork.linkedIdentities(links: Map<String, TmdbIdentity>): List<TmdbIdentity> =
    media.mapNotNull { links[it.file.id] }.distinct()

private fun List<LibraryWork>.asSeries(): LibraryWork {
    val ordered = sortedBy { work -> work.seasons.firstNotNullOfOrNull(LibrarySeason::number) ?: Int.MAX_VALUE }
    val named = ordered.firstOrNull { work -> work.media.any { it.manual != null } } ?: ordered.first()
    return named.copy(
        category = if (any { it.category == LibraryCategory.Anime }) LibraryCategory.Anime else LibraryCategory.Series,
        media = ordered.flatMap(LibraryWork::media),
    )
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
