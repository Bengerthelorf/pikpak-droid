package com.snaix.pikpak.library.metadata

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.library.AdultLibraryMetadata
import com.snaix.pikpak.library.LibraryPresentation
import com.snaix.pikpak.library.cache.*
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.library.theporndb.ThePornDbMatch
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach

/** The library refresh owns network and face detection. Directory rows only read saved artwork. */
internal class ActorPortraits(context: Context, data: LibraryPresentation) {
    private val app = context.applicationContext
    private val owner = data.owner
    private val metaRevision = data.metaTubeConfiguration
    private val pornRevision = data.thePornDbConfiguration
    private val epoch = app.appPrivacy?.accessEpoch
    private val connection by lazy { MetaTubeConfigStore(app).readActive() }
    private val client by lazy { connection?.let(::MetaTubeClient) }
    private val store by lazy { LibraryArtworkStore(app, owner) }
    private val sources = mutableMapOf<String, MutableMap<String, MetaTubeMatch>>()
    private val covers = mutableMapOf<String, MutableList<AdultPoster>>()
    private val names = linkedMapOf<String, String>()
    private val images = LruCache<String, Bitmap>(32)
    private val workers = Dispatchers.IO.limitedParallelism(2)

    private companion object {
        val changes = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16)
    }

    fun updates(name: String) = changes.filter { it.first == owner && it.second == name.lowercase() }
        .onEach { images.remove(it.second) }

    fun include(match: AdultLibraryMetadata) {
        match.cast.map(String::trim).filter(String::isNotEmpty).forEach { names.putIfAbsent(it.lowercase(), it) }
        if (match is MetaTubeMatch) {
            for (name in match.cast) {
                val key = name.trim().lowercase()
                val bySite = sources.getOrPut(key) { linkedMapOf() }
                val site = if (match.movie.local) match.movie.provider else "remote"
                if (site !in bySite || match.portraits?.containsKey(name) == true) bySite[site] = match
            }
        }
        val key = match.cast.singleOrNull()?.trim()?.lowercase() ?: return
        val poster = when (match) {
            is MetaTubeMatch -> MetaTubePoster(owner, match.movie, metaRevision)
            is ThePornDbMatch -> ThePornDbPoster(owner, match.id, match.posterUrl ?: return, pornRevision)
            else -> return
        }
        covers.getOrPut(key) { mutableListOf() }.add(poster)
    }

    private fun current(poster: AdultPoster) =
        app.appPrivacy?.accessEpoch == epoch && AdultArtwork.current(app, poster)

    private fun portrait(match: MetaTubeMatch, name: String, refresh: Boolean): Bitmap? {
        val config = connection ?: return null
        val origin = if (match.movie.local) {
            val site = config.sources.firstOrNull { it.provider == match.movie.provider } ?: return null
            config.sites.origin(site)
        } else config.endpoint.toString()
        return store.load("actor:$origin:${name.lowercase()}", { decodeAdultPoster(it, 160) }) {
            if (refresh) client?.portrait(match, name) else null
        }
    }

    private fun crop(poster: AdultPoster, refresh: Boolean, absent: () -> Unit = {}): Bitmap? {
        val key = when (poster) {
            is MetaTubePoster -> poster.cacheKey(connection?.endpoint ?: return null)
            is ThePornDbPoster -> poster.cacheKey
        }
        return store.load("face-v1:$key", { decodeAdultPoster(it, 160) }) {
            if (!refresh) return@load null
            val cover = store.load(key, { decodeAdultPoster(it, 320) }) { absent(); null }
            cover?.let(::coverPortrait)
        }
    }

    private fun attempt(read: () -> Bitmap?): Bitmap? = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) { null }

    suspend fun load(name: String, refresh: Boolean = false): Bitmap? {
        val key = name.lowercase()
        val matches = sources[key]?.values.orEmpty()
        val posters = covers[key].orEmpty().distinct()
        val source = matches.firstOrNull()?.let { MetaTubePoster(owner, it.movie, metaRevision) }
            ?: posters.firstOrNull() ?: return null
        if (!current(source)) return null
        images.get(key)?.let { return it }
        var missingCover: AdultPoster? = null
        var image = runInterruptible(workers) {
            if (!current(source)) return@runInterruptible null
            matches.firstNotNullOfOrNull { attempt { portrait(it, name, false) } }
                ?: (if (refresh) matches.firstNotNullOfOrNull { attempt { portrait(it, name, true) } } else null)
                ?: posters.firstNotNullOfOrNull { poster ->
                    if (current(poster)) attempt {
                        crop(poster, refresh) { if (missingCover == null) missingCover = poster }
                    } else null
                }
        }
        // Try all local covers first. During refresh, fill at most one missing single-cast
        // poster through the normal library cache and use it for the same local crop.
        val fallback = missingCover
        if (image == null && refresh && fallback != null && current(fallback)) {
            image = try {
                AdultArtwork.load(app, fallback)?.let { runInterruptible(workers) { crop(fallback, true) } }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { null }
        }
        if (!current(source)) return null
        if (image != null) images.put(key, image)
        return image
    }

    suspend fun refresh(queue: LibraryCacheQueue.Session?, current: () -> Boolean, report: (LibraryScanProgress) -> Unit) {
        val people = names.filterKeys { it in sources || it in covers }
        if (people.isEmpty()) return
        val entries = people.map { (key, name) -> "portrait:$key" to name }
        queue?.enqueue(entries, entries.mapTo(mutableSetOf()) { it.first })
        var checked = 0
        var available = 0
        fun publish() = report(LibraryScanProgress(checked, entries.size, available, LibraryScanPhase.Portraits))
        publish()
        var last = android.os.SystemClock.elapsedRealtime()
        entries.metadataResults(2, current) { (id, name) ->
            queue?.running(id)
            val found = load(name, refresh = true) != null
            if (found) changes.emit(owner to name.lowercase())
            queue?.complete(id, if (found) LibraryCacheOutcome.Cached else LibraryCacheOutcome.Checked)
            found
        }.collect { found ->
            checked++
            if (found) available++
            val now = android.os.SystemClock.elapsedRealtime()
            if (checked == entries.size || now - last >= 120) {
                publish()
                last = now
            }
        }
    }
}
