package com.snaix.pikpak.workspace

import android.app.Application
import android.os.SystemClock
import android.util.LruCache
import com.snaix.pikpak.*
import com.snaix.pikpak.account.*
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.*
import com.snaix.pikpak.library.cache.*
import com.snaix.pikpak.library.metadata.*
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.library.theporndb.ThePornDbClient
import com.snaix.pikpak.library.theporndb.ThePornDbConfigStore
import com.snaix.pikpak.library.theporndb.ThePornDbMatch
import com.snaix.pikpak.library.tmdb.*
import com.snaix.pikpak.player.*
import com.snaix.pikpak.settings.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal suspend fun CloudModel.matchLibraryMetadata(
    access: PlaybackAccess,
    initial: LibraryPresentation,
    route: WorkspaceLocation?,
    queue: LibraryCacheQueue.Session?,
    resume: LibraryResume? = null,
    onProgress: (LibraryScanProgress) -> Unit,
): Boolean {
    val activeFile = route?.libraryFileId
    val candidates = if (activeFile == null) {
        initial.works.sortedBy { it.metadata.usesDefaults }
    } else listOfNotNull(initial.workContaining(activeFile))
    val (skipped, works) = candidates.partition {
        it.local != null || !it.metadata.automatic || skipsMetadata(access.owner, it)
    }
    val app = getApplication<Application>()
    val privacy = app.appPrivacy
    val privacyEpoch = privacy?.accessEpoch
    val language = libraryLanguage()
    val tmdbEpoch = TmdbCatalog.revision.value
    val metaTubeEpoch = MetaTubeConfigStore.revision.value
    val thePornDbEpoch = ThePornDbConfigStore.revision.value
    val policyRevision = libraryMetadataPolicyRevision
    val adult = adultMetadataEnabled(app)
    fun validEpoch() = libraryMetadataPolicyRevision == policyRevision && tmdbEpoch == TmdbCatalog.revision.value &&
        metaTubeEpoch == MetaTubeConfigStore.revision.value && thePornDbEpoch == ThePornDbConfigStore.revision.value &&
        adult == adultMetadataEnabled(app) &&
        privacy?.accessEpoch == privacyEpoch && privacy?.state?.value?.locked != true
    fun current() = (route == null || location === route) &&
        access == playbackAccess() && language == libraryLanguage() && validEpoch()

    if (queue != null) {
        fun id(work: LibraryWork) = "match:" + work.media.first().file.id
        queue.enqueue(skipped.map { id(it) to initial.displayTitle(it) },
            skipped.filter(initial::isNsfw).mapTo(mutableSetOf(), ::id))
        for (work in skipped) queue.complete(id(work), LibraryCacheOutcome.Skipped)
    }
    val canSearchTmdb = tmdbCatalog.hasToken() && works.any { work ->
        LibraryMetadataProvider.Tmdb in work.metadata.searchOrder && work.tmdbQuery() != null
    }
    val canLoadMetaTube = adult && metaTubeConfig.active && works.any { work ->
        initial.metaTubeMatch(work)?.needsDetails == true ||
            (LibraryMetadataProvider.MetaTube in work.metadata.searchOrder && work.metaTubeEligible && work.metaTubeNumber() != null)
    }
    val canEnrichTmdb = activeFile == null && tmdbCatalog.hasToken() &&
        works.any { work -> initial.tmdbIdentity(work) != null && initial.tmdbMatch(work)?.needsDetails != false }
    val canLoadThePornDb = adult && thePornDbConfig.active && works.any { work ->
        LibraryMetadataProvider.ThePornDb in work.metadata.searchOrder && work.metaTubeEligible && work.metaTubeNumber() != null
    }
    var working = initial
    suspend fun finishBatch(complete: Boolean): Boolean {
        if (route == null && adult && current()) {
            val portraits = ActorPortraits(app, working)
            working.works.asSequence().filter { it.metadata.automatic && !skipsMetadata(access.owner, it) }.mapNotNull(working::nsfwMetadata).forEach(portraits::include)
            portraits.refresh(queue, ::current, onProgress)
        }
        return current() && complete
    }
    if (!canSearchTmdb && !canLoadMetaTube && !canEnrichTmdb && !canLoadThePornDb) return finishBatch(true)

    val progress = MatchingProgress(works.sumOf { it.media.size }) {
        if (activeFile == null && current()) onProgress(it)
    }
    val metaTubeParallelism = metaTubeLibraryLookups(app)
    fun presentation() = if (route == null) working else library
    val token = if (canSearchTmdb || canEnrichTmdb) metadataCredential(tmdbCatalog::token) else null
    val metaTube = if (canLoadMetaTube) metadataCredential(metaTubeConfig::readActive) else null
    val metaTubeClient = metaTube?.let(::MetaTubeClient)
    val automaticClients = metaTube?.automaticClients().orEmpty()
    val thePornDbToken = if (canLoadThePornDb) metadataCredential(thePornDbConfig::readActive) else null
    val thePornDbClient = thePornDbToken?.let { ThePornDbClient(it) }
    val requests = LibraryMetadataRequests(metaTubeParallelism, ::current)
    var incomplete = false
    var unpublished = 0
    var publishedAt = 0L
    fun shouldPublish() = activeFile != null || publishedAt == 0L ||
        (unpublished >= 4 && SystemClock.elapsedRealtime() - publishedAt >= 1_000L)
    var adultClassificationChanged = false

    fun taskKey(kind: String, work: LibraryWork) = "$kind:${work.media.first().file.id}"

    fun planTasks(kind: String, planned: List<LibraryWork>) {
        if (queue == null || planned.isEmpty()) return
        val data = presentation() ?: initial
        val hidden = mutableSetOf<String>()
        val tasks = planned.map { work ->
            val key = taskKey(kind, work)
            if (data.isNsfw(work)) hidden += key
            key to data.displayTitle(work)
        }
        queue.enqueue(tasks, hidden)
    }

    val scopeKey = digestKey(language, adult.toString(), token.orEmpty(), metaTube?.endpoint.toString(),
        metaTube?.token.orEmpty(), thePornDbToken.orEmpty(), metaTube?.remote.toString(),
        *metaTube?.sources.orEmpty().map { site ->
            digestKey(site.id, metaTube?.sites?.hosts?.get(site).orEmpty(), site.rule.toString())
        }.toTypedArray())
    fun receipt(kind: String, work: LibraryWork): String? {
        val data = presentation() ?: initial
        val identity = when (kind) {
            "adult-details" -> data.metaTubeBinding(work)?.movie?.let { it.provider + "/" + it.id }
            "match" -> null
            else -> data.tmdbIdentity(work)?.key
        }
        return resume?.key(scopeKey, kind, work, identity)
    }
    suspend fun remember(key: String?, outcome: LibraryCacheOutcome) {
        if (resume != null && key != null && current()) withContext(Dispatchers.IO) {
            resume.journal.record(resume.run, key, outcome)
        }
    }

    suspend fun <T> detailTask(kind: String, work: LibraryWork, outcome: (T) -> LibraryCacheOutcome,
                               action: suspend () -> T): T? {
        val key = taskKey(kind, work)
        val receipt = receipt(kind, work)
        receipt?.let { resume?.completed?.get(it) }?.let {
            queue?.complete(key, it)
            return null
        }
        if (receipt != null && resume != null && receipt in resume.recentMisses) {
            queue?.complete(key, LibraryCacheOutcome.Skipped)
            return null
        }
        queue?.running(key)
        return action().also {
            if (current()) {
                val result = outcome(it)
                if (result == LibraryCacheOutcome.Unavailable) incomplete = true
                remember(receipt, result)
                queue?.complete(key, result)
            }
        }
    }

    suspend fun publish() {
        if (unpublished == 0 || !current()) return
        if (adultClassificationChanged) {
            WorkspaceWidget.refresh(app)
            adultClassificationChanged = false
        }
        if (route == null) {
            val previous = library
            working = showLibrary(access, offscreen = true) ?: return
            refreshVisibleLibraryDetail(previous, working)
        }
        else showLibrary(access)
        unpublished = 0
        publishedAt = SystemClock.elapsedRealtime()
    }

    suspend fun <T> store(change: (String) -> T): T? {
        if (!current()) return null
        val operation = currentCoroutineContext()
        return try {
            withVerifiedAccountData { owner ->
                operation.ensureActive()
                if (owner == access.owner && validEpoch()) change(owner) else null
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // A database failure must never be journalled as an empty search.
            if (resume != null) throw error
            null
        }
    }

    planTasks("match", works)
    val keys = withContext(Dispatchers.Default) {
        if (resume == null) emptyMap() else works.associate { work ->
            taskKey("match", work) to resume.key(scopeKey, "match", work)
        }
    }
    val remaining = works.filter { work ->
        val key = taskKey("match", work)
        val done = keys[key]?.let { fingerprint ->
            resume?.completed?.get(fingerprint) ?: LibraryCacheOutcome.Skipped.takeIf {
                resume != null && fingerprint in resume.recentMisses
            }
        }
        if (done != null) {
            queue?.complete(key, done)
            progress.checked(work.media.size, done == LibraryCacheOutcome.Matched)
        }
        done == null
    }
    progress.publishMatches()
    coroutineScope {
        val tmdbResults = LibraryMetadataMemo<Pair<TmdbQuery, String?>, LibraryLookup<TmdbWork>>(this)
        val metaTubeResults = LibraryMetadataMemo<String, LibraryLookup<MetaTubeMatch>>(this)
        val thePornDbResults = LibraryMetadataMemo<String, LibraryLookup<ThePornDbMatch>>(this)
        suspend fun matchWork(work: LibraryWork, key: String): LibraryMetadataProvider? {
            val data = presentation() ?: return null
            val files = work.media.map { it.file.id }
            val priorMetaTube = data.metaTubeBinding(work)
            val priorTmdb = data.tmdbBinding(work)
            val priorThePornDb = data.thePornDbBinding(work)
            if (priorMetaTube?.automatic == false || data.hasManualTmdb(work)) {
                queue?.complete(key, LibraryCacheOutcome.Cached)
                return null
            }
            var failed = false
            var queried = false
            for (provider in work.metadata.searchOrder) {
                if (!current()) return null
                val alreadyMatched = when (provider) {
                    LibraryMetadataProvider.Tmdb -> priorTmdb != null
                    LibraryMetadataProvider.MetaTube -> priorMetaTube != null
                    LibraryMetadataProvider.ThePornDb -> priorThePornDb != null
                    else -> false
                }
                if (alreadyMatched) {
                    queue?.complete(key, LibraryCacheOutcome.Cached)
                    return null
                }
                val changed = when (provider) {
                    LibraryMetadataProvider.Tmdb -> {
                        val query = work.tmdbQuery() ?: continue
                        if (token == null) continue
                        val movieFile = work.media.singleOrNull()?.takeIf { item ->
                            query.kind == TmdbKind.Movie && (item.binding?.part ?: item.parsed.part)?.episode == null
                        }?.file
                        val lookup = query to movieFile?.id
                        val key = Triple(access.owner, language, lookup)
                        if (key in libraryTmdbMisses) continue
                        queried = true
                        val match = tmdbResults.get(lookup) {
                            requests.lookup(provider) {
                                tmdbClient.match(token, query, language, movieFile?.let { file ->
                                    { readLibraryMovieDuration(access, file, ::current) }
                                }).also {
                                    if (it == null && current()) libraryTmdbMisses.record(key)
                                }
                            }
                        }.also { if (it.failed) failed = true }.value ?: continue
                        store { owner ->
                            tmdbCatalog.bindAutomatic(owner, language, files.toSet(), match, tmdbEpoch,
                                checkedSeries = query.seasonEpisodes.isNotEmpty())
                        } == true
                    }
                    LibraryMetadataProvider.MetaTube -> {
                        if (!work.metaTubeEligible || metaTube == null || metaTubeClient == null) continue
                        val number = work.metaTubeNumber() ?: continue
                        val title = work.metaTubeTitleQuery()
                        val lookupKey = digestKey(number, title.orEmpty())
                        val key = Triple(access.owner, metaTubeEpoch, lookupKey)
                        if (key in libraryMetaTubeMisses) continue
                        val allowed = store { owner -> metaTubeMatches.allowsAutomatic(owner, files, metaTube.endpoint, number) }
                        if (allowed != true) continue
                        queried = true
                        val match = metaTubeResults.get(lookupKey) {
                            metaTubeConfig.lookupMetaTubeMatch(automaticClients, requests, number, title, ::current).also {
                                if (!it.failed && it.value == null && current())
                                    libraryMetaTubeMisses.record(key)
                            }
                        }.also { if (it.failed) failed = true }.value ?: continue
                        store { owner -> metaTubeMatches.bindAutomatic(owner, files, metaTube.endpoint, match, metaTubeEpoch) } == true
                    }
                    LibraryMetadataProvider.ThePornDb -> {
                        if (!work.metaTubeEligible || thePornDbClient == null) continue
                        val number = work.metaTubeNumber() ?: continue
                        val key = Triple(access.owner, thePornDbEpoch, number)
                        if (key in libraryThePornDbMisses) continue
                        queried = true
                        val match = thePornDbResults.get(number) {
                            requests.lookup(provider) {
                                thePornDbClient.match(number).also {
                                    if (it == null && current()) libraryThePornDbMisses.record(key)
                                }
                            }
                        }.also { if (it.failed) failed = true }.value ?: continue
                        store { owner -> thePornDbMatches.bind(owner, files.first(), match, thePornDbEpoch) } == true
                    }
                    else -> continue
                }
                if (changed) return provider
                queried = false
            }
            if (failed) {
                incomplete = true
                queue?.complete(key, LibraryCacheOutcome.Unavailable)
            } else if (queried) {
                queue?.complete(key, LibraryCacheOutcome.NoMatch)
            }
            return null
        }
        // Provision workers for every local site. The scheduler shares one limit in ordered mode.
        val localCount = automaticClients.keys.count { it != null }.coerceAtLeast(1)
        val parallelism = TMDB_LIBRARY_LOOKUPS + metaTubeParallelism * localCount + if (thePornDbClient == null) 0 else 1
        remaining.metadataResults(parallelism, ::current) { work ->
            val key = taskKey("match", work)
            queue?.running(key)
            val matched = matchWork(work, key)
            if (current()) {
                if (matched == LibraryMetadataProvider.MetaTube || matched == LibraryMetadataProvider.ThePornDb) {
                    queue?.markSensitive(key)
                }
                val outcome = when {
                    matched != null -> LibraryCacheOutcome.Matched
                    else -> LibraryCacheOutcome.Checked
                }
                val result = queue?.outcome(key) ?: outcome
                remember(keys[key], result)
                queue?.complete(key, result)
            }
            work.media.size to matched
        }.collect { (fileCount, matchedProvider) ->
            if (current()) {
                progress.checked(fileCount, matchedProvider != null)
                if (matchedProvider != null) {
                    if (matchedProvider == LibraryMetadataProvider.MetaTube ||
                        matchedProvider == LibraryMetadataProvider.ThePornDb) adultClassificationChanged = true
                    recordLibraryMatch()
                    unpublished++
                    if (shouldPublish()) publish()
                    if (activeFile != null && current()) {
                        selectLibrarySeason(librarySeason)
                        loadLibraryAdultArtwork()
                    }
                }
                progress.publishMatches(immediate = false)
            }
        }
    }
    publish()
    progress.publishMatches()

    data class SeriesTask(val work: LibraryWork, val identity: TmdbIdentity, val query: TmdbQuery, val files: Set<String>)
    val matched = presentation() ?: initial
    val series = if (token == null) emptyList() else works.mapNotNull { work ->
        val identity = matched.tmdbIdentity(work)?.takeIf { it.kind == TmdbKind.Tv } ?: return@mapNotNull null
        if (matched.hasManualTmdb(work) || LibraryMetadataProvider.Tmdb !in work.metadata.searchOrder) return@mapNotNull null
        val query = work.tmdbQuery()?.takeIf { it.year != null && it.seasonEpisodes.isNotEmpty() } ?: return@mapNotNull null
        val files = work.media.mapTo(mutableSetOf()) { it.file.id }
        if (files.none { matched.tmdbLinks[it] == identity && it !in matched.tmdbCheckedSeriesFiles }) return@mapNotNull null
        SeriesTask(work, identity, query, files)
    }
    fun pendingAdultDetails(data: LibraryPresentation): List<Pair<LibraryWork, MetaTubeMatch>> {
        if (metaTubeClient == null) return emptyList()
        return works.mapNotNull { work ->
            data.metaTubeMatch(work)?.takeIf(MetaTubeMatch::needsDetails)?.let { work to it }
        }
    }
    fun pendingTmdbDetails(data: LibraryPresentation): List<Pair<LibraryWork, TmdbIdentity>> {
        if (activeFile != null || token == null) return emptyList()
        val detailed = mutableSetOf<TmdbIdentity>()
        return works.mapNotNull { work ->
            val identity = data.tmdbIdentity(work) ?: return@mapNotNull null
            if (data.tmdbMatch(work)?.needsDetails == false || !detailed.add(identity)) return@mapNotNull null
            work to identity
        }
    }
    var adultDetails = pendingAdultDetails(matched)
    progress.publishDetails(series.size + adultDetails.size + pendingTmdbDetails(matched).size)

    if (token != null) {
        planTasks("series", series.map(SeriesTask::work))
        series.metadataResults(TMDB_LIBRARY_LOOKUPS, ::current) { (work, identity, query, files) ->
            var failed = false
            detailTask("series", work, { check ->
                when {
                    check is TmdbSeriesCheck.Replace -> LibraryCacheOutcome.Matched
                    failed -> LibraryCacheOutcome.Unavailable
                    check == null -> LibraryCacheOutcome.NoDetails
                    else -> LibraryCacheOutcome.Checked
                }
            }) {
                val check = requests.lookup(LibraryMetadataProvider.Tmdb) {
                    tmdbClient.correctTvMatch(token, query, language, identity)
                }.also { failed = it.failed }.value ?: return@detailTask null
                val changed = when (check) {
                    TmdbSeriesCheck.Confirmed -> store { owner ->
                        tmdbCatalog.markAutomaticSeriesChecked(owner, files, identity, tmdbEpoch)
                    } == true
                    is TmdbSeriesCheck.Replace -> store { owner ->
                        tmdbCatalog.bindAutomatic(owner, language, files, check.work, tmdbEpoch,
                            replacing = identity, checkedSeries = true)
                    } == true
                    TmdbSeriesCheck.Unresolved -> false
                }
                check.takeIf { changed }
            }
        }.collect { check ->
            progress.detailChecked()
            if (check != null && current()) {
                unpublished++
                if (check is TmdbSeriesCheck.Replace) {
                    publish()
                    if (activeFile != null && current()) selectLibrarySeason(librarySeason)
                }
            }
        }
        publish()
    }

    // Match every discoverable title before spending requests on richer details.
    if (metaTube != null && metaTubeClient != null) {
        val updated = presentation() ?: initial
        if (updated !== matched) {
            adultDetails = pendingAdultDetails(updated)
            progress.publishDetails(series.size + adultDetails.size + pendingTmdbDetails(updated).size)
        }
        planTasks("adult-details", adultDetails.map { it.first })
        coroutineScope {
            val details = LibraryMetadataMemo<Pair<String, String>, LibraryLookup<MetaTubeMatch>>(this)
            adultDetails.metadataResults(metaTubeParallelism, ::current) { (work, match) ->
                detailTask("adult-details", work, { it }) {
                    val result = details.get(match.movie.provider to match.movie.id) {
                        requests.lookup(LibraryMetadataProvider.MetaTube) { metaTubeClient.details(match.movie) }
                    }
                    val refreshed = result.value ?: return@detailTask result.emptyDetails()
                    val files = work.media.map { it.file.id }
                    val saved = store { owner ->
                        metaTubeMatches.refresh(owner, files, metaTube.endpoint, match, refreshed, metaTubeEpoch)
                    }
                    if (saved == true) LibraryCacheOutcome.DetailsUpdated else LibraryCacheOutcome.Checked
                }
            }.collect { changed ->
                progress.detailChecked()
                if (changed == LibraryCacheOutcome.DetailsUpdated && current()) {
                    recordLibraryMatch()
                    unpublished++
                    if (shouldPublish()) publish()
                    if (activeFile != null && current()) loadLibraryAdultArtwork()
                }
            }
        }
        publish()
    }
    if (activeFile != null || token == null) return finishBatch(!incomplete)
    val pending = pendingTmdbDetails(presentation() ?: initial)
    // Correcting a series match can change which TMDB titles still need details.
    progress.publishDetails(series.size + adultDetails.size + pending.size)
    planTasks("tmdb-details", pending.map { it.first })
    pending.metadataResults(TMDB_LIBRARY_LOOKUPS, ::current) { (work, identity) ->
        detailTask("tmdb-details", work, { it }) {
            val result = requests.lookup(LibraryMetadataProvider.Tmdb) { tmdbClient.details(token, identity, language) }
            val localized = result.value ?: return@detailTask result.emptyDetails()
            val saved = store { owner -> tmdbCatalog.refresh(owner, language, localized, tmdbEpoch) }
            if (saved == true) LibraryCacheOutcome.DetailsUpdated else LibraryCacheOutcome.Checked
        }
    }.collect { changed ->
        progress.detailChecked()
        if (changed == LibraryCacheOutcome.DetailsUpdated && current()) {
            unpublished++
            if (shouldPublish()) publish()
        }
    }
    publish()
    progress.publishDetails()
    return finishBatch(!incomplete)
}

internal fun LibraryLookup<*>.emptyDetails() =
    if (failed) LibraryCacheOutcome.Unavailable else LibraryCacheOutcome.NoDetails

private suspend fun <T> metadataCredential(read: () -> T?): T? = try {
    withContext(Dispatchers.IO) { read() }
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}

internal class RecentMisses<K : Any> {
    private val expiry = LruCache<K, Long>(256)

    operator fun contains(key: K) = (expiry.get(key) ?: 0L) > SystemClock.elapsedRealtime()

    fun record(key: K) {
        expiry.put(key, SystemClock.elapsedRealtime() + 30 * 60_000L)
    }

    fun clear() = expiry.evictAll()
}
