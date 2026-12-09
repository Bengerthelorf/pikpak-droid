package com.snaix.pikpak

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.CancellationException

internal data class WidgetPlayback(
    val file: CloudFile,
    val record: WatchRecord,
    val title: String,
    val subtitle: String? = null,
    val artwork: Bitmap? = null,
    val missingPoster: TmdbPoster? = null,
)

internal class WidgetLibrary(private val context: Context) {
    private val history = WatchHistory(context)

    private data class Catalog(
        val bindings: Map<String, ScreenBinding>,
        val tmdb: TmdbLibraryCache?,
        val library: LibraryPresentation,
    )

    private fun readLibrary(owner: String) = runCatching { MediaLibraryStore(context).read(owner) }.getOrNull()

    private fun candidates(profile: AccountProfile, saved: LibraryAccount?): List<WidgetPlayback> {
        val owner = profile.dataScope
        val queue = PlaybackQueues(context).read(owner)
        val files = saved?.sources.orEmpty().asSequence().flatMap { it.files.orEmpty() }.associateBy(CloudFile::id)
        val queued = queue?.videos.orEmpty().associateBy(QueueVideo::id)
        val listings = DriveListingCache(context)
        val cachedFolders = mutableMapOf<String, Map<String, CloudFile>>()
        val scoped = history.legacyRecords(owner).toMutableMap()
        history.deviceRecords(owner).forEach { (id, device) ->
            val legacy = scoped[id]
            val legacyTime = legacy?.updatedAt?.cloudInstant()
            val deviceTime = device.updatedAt?.cloudInstant()
            scoped[id] = if (legacy != null && legacyTime != null && deviceTime != null && legacyTime > deviceTime) {
                legacy.copy(title = device.title)
            } else device
        }
        val (records, finished) = libraryWatchEvidence(history.cached(profile.coreOwner), scoped, queue)
        return records.values.asSequence().filter { it.fileId !in finished && !it.finished && it.resumeMs > 0 }
            .sortedByDescending { it.updatedAt?.cloudInstant() }
            .mapNotNull { record ->
                val video = queued[record.fileId]
                val file = files[record.fileId] ?: video?.parent?.let { parent ->
                    cachedFolders.getOrPut(parent) { listings.read(owner, parent).orEmpty().associateBy(CloudFile::id) }[record.fileId]
                } ?: video?.file()
                    ?: CloudFile(record.fileId, record.title, folder = false)
                if (file.category == FileCategory.Video) WidgetPlayback(file, record, file.name) else null
            }.toList()
    }

    fun find(profile: AccountProfile, id: String): WidgetPlayback? {
        val owner = profile.dataScope
        val saved = readLibrary(owner)
        val candidate = candidates(profile, saved).firstOrNull { it.file.id == id } ?: return null
        val metaTube = MetaTubeMatchStore(context).nsfwBinding(owner, id)
        val thePornDb = ThePornDbMatchStore(context).nsfwBinding(owner, id)
        return candidate.takeUnless {
            matchesLibraryNsfwBindings(metaTube, thePornDb) { metaTubeNumberInFilename(it.file.name) }
        }
    }

    private fun readCatalog(owner: String, saved: LibraryAccount?, candidates: List<WidgetPlayback>): Catalog {
        val bindings = runCatching { ScreenBindings(context).read(owner) }.getOrDefault(emptyMap())
        val tmdb = TmdbCatalog(context)
        val matches = if (tmdb.hasToken()) {
            runCatching { tmdb.library(owner, tmdbMetadataLanguage(context)) }.getOrNull()
        } else null
        val works = saved?.let { account ->
            LibraryDatabase.get(context).grouping.resolve(owner, account, bindings, matches?.links.orEmpty())
        }.orEmpty()
        val candidateIds = candidates.mapTo(mutableSetOf()) { it.file.id }
        val relevantIds = candidateIds + works.asSequence().filter { work -> work.media.any { it.file.id in candidateIds } }
            .flatMap { it.media.asSequence() }.map { it.file.id }
        val metaTubeNsfw = MetaTubeMatchStore(context).nsfwBindings(owner, relevantIds.asSequence())
        val thePornDbNsfw = ThePornDbMatchStore(context).read(owner, relevantIds.asSequence(), includeMetadata = false).nsfwBindings
        val presentation = LibraryPresentation(
            owner, saved?.sources.orEmpty(), works, saved?.annotations.orEmpty(), emptyMap(), incomplete = false,
            tmdb = matches?.works.orEmpty(), tmdbLinks = matches?.links.orEmpty(), tmdbArtwork = matches?.artwork.orEmpty(),
            tmdbManualFiles = matches?.manualFiles.orEmpty(), nsfwBindings = metaTubeNsfw, thePornDbNsfwBindings = thePornDbNsfw,
        )
        return Catalog(bindings, matches, presentation)
    }

    fun cards(profile: AccountProfile): List<WidgetPlayback> {
        val owner = profile.dataScope
        val saved = readLibrary(owner)
        val candidates = candidates(profile, saved)
        if (candidates.isEmpty()) return emptyList()
        val (bindings, matches, presentation) = readCatalog(owner, saved, candidates)
        val disk = PreviewDiskCache(context) { owner }
        val seen = mutableSetOf<String>()
        val result = mutableListOf<WidgetPlayback>()
        for (candidate in candidates) {
            val file = candidate.file
            if (presentation.isNsfw(file)) continue
            val parsed = parseScreenTitle(file.name)
            val media = ScreenMedia(file, parsed, bindings[file.id])
            val work = presentation.workContaining(file.id)
            val identity = if (work != null) presentation.tmdbIdentity(work) else matches?.links?.get(file.id)
            val key = identity?.key ?: media.binding?.key?.work?.toString() ?: file.id
            if (!seen.add(key)) continue
            val match = if (work != null) presentation.tmdbMatch(work) else matches?.works?.get(file.id)
            val part = media.manual?.part ?: parsed.part
            val subtitle = part?.takeIf { it.kind == ScreenKind.Episode }?.episode?.let { episode ->
                val seasonTitle = context.getString(R.string.screen_season_value, part.season ?: 1)
                val episodeTitle = part.lastEpisode?.let { context.getString(R.string.screen_episode_range, episode, it) }
                    ?: context.getString(R.string.screen_episode_value, episode)
                "$seasonTitle · $episodeTitle"
            }
            val art = identity?.let { matches?.artwork?.get(it.key) }
            val choices = listOfNotNull(
                art?.poster,
                match?.poster?.let { TmdbArtChoice(it, TmdbArt.Poster) },
                art?.hero,
                match?.backdrop?.let { TmdbArtChoice(it, TmdbArt.Backdrop) },
            )
            val preferred = choices.firstOrNull()
            val cached = preferred?.let { TmdbArtwork.cached(owner, it.path, it.type) }
            val image = cached ?: choices.drop(1).firstNotNullOfOrNull { TmdbArtwork.cached(owner, it.path, it.type) }
                ?: disk.read(file.previewDiskKey("thumbnail"), owner)
            val title = media.manual?.title ?: match?.title ?: parsed.title.ifBlank { file.name }
            result += candidate.copy(title = title, subtitle = subtitle, artwork = image?.widgetSize(featured = result.isEmpty()),
                missingPoster = preferred?.takeIf { cached == null }?.let { TmdbPoster(owner, it.path, posterClient, it.type) })
            if (result.size == 3) break
        }
        return result
    }

    suspend fun loadPoster(card: WidgetPlayback, featured: Boolean): WidgetPlayback {
        val poster = card.missingPoster ?: return card
        val policy = readLibrary(poster.owner)?.metadataByFile()?.get(card.file.id)
        if (policy?.allows(LibraryMetadataProvider.Tmdb) == false) return card.copy(missingPoster = null)
        TmdbArtwork.cached(poster.owner, poster.path, poster.type)?.let { return card.copy(artwork = it.widgetSize(featured)) }
        val now = SystemClock.elapsedRealtime()
        val lastAttempt = posterAttempts.get(poster)
        if (lastAttempt != null && now - lastAttempt < 60_000) return card
        posterAttempts.put(poster, now)
        return try {
            val image = TmdbArtwork.load(context, poster, if (featured) 256 else 128)?.first ?: return card
            card.copy(artwork = image.widgetSize(featured))
        } catch (cancellation: CancellationException) {
            posterAttempts.remove(poster)
            throw cancellation
        } catch (_: Exception) {
            card
        }
    }

    private fun Bitmap.widgetSize(featured: Boolean): Bitmap {
        val factor = (if (featured) 384f else 160f) / maxOf(width, height)
        if (factor >= 1) return this
        return Bitmap.createScaledBitmap(this, (width * factor).toInt().coerceAtLeast(1),
            (height * factor).toInt().coerceAtLeast(1), true)
    }

    private companion object {
        val posterClient = TmdbClient { url, token, limit -> tmdbRead(url, token, limit, timeoutMillis = 2200) }
        val posterAttempts = LruCache<TmdbPoster, Long>(24)
    }
}
