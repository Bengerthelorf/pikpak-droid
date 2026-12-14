package com.snaix.pikpak.library.tmdb

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.LibraryCategory
import com.snaix.pikpak.library.classifyShelf
import com.snaix.pikpak.library.concertKeyword
import com.snaix.pikpak.library.LibraryWork
import com.snaix.pikpak.library.cache.*
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.sync.PersonalSection
import com.snaix.pikpak.sync.libraryRecordSection
import com.snaix.pikpak.sync.personalLibraryFileId
import com.snaix.pikpak.sync.personalTmdbKey
import com.snaix.pikpak.sync.sameRecord
import com.snaix.pikpak.transfer.writeAtomic
import com.snaix.pikpak.workspace.isFractionTitle
import com.snaix.pikpak.workspace.normalizeScreenText
import com.snaix.pikpak.workspace.screenTitleKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

internal enum class TmdbKind(val endpoint: String) { Movie("movie"), Tv("tv") }

internal data class TmdbIdentity(val kind: TmdbKind, val id: Int) {
    val key get() = "${kind.endpoint}:$id"
    fun json() = JSONObject().put("id", id).put("kind", kind.name)

    companion object {
        fun from(json: JSONObject) = TmdbIdentity(TmdbKind.valueOf(json.getString("kind")), json.getInt("id"))
    }
}

internal data class TmdbLibraryCache(
    val links: Map<String, TmdbIdentity>,
    val works: Map<String, TmdbWork>,
    val artwork: Map<String, TmdbWorkArtwork>,
    val manualFiles: Set<String>,
    val checkedSeriesFiles: Set<String>,
)

private data class TmdbLink(val identity: TmdbIdentity, val automatic: Boolean = false, val checkedSeries: Boolean = false) {
    fun json() = identity.json().put("automatic", automatic).apply { if (checkedSeries) put("checkedSeries", true) }
}

internal sealed interface TmdbSeriesCheck {
    data object Confirmed : TmdbSeriesCheck
    data class Replace(val work: TmdbWork) : TmdbSeriesCheck
    data object Unresolved : TmdbSeriesCheck
}

private fun JSONArray?.ids(): Set<Int> = if (this == null) emptySet() else buildSet {
    for (i in 0 until length()) {
        val id = optJSONObject(i)?.optInt("id") ?: optInt(i)
        if (id > 0) add(id)
    }
}

internal data class TmdbWork(
    val id: Int,
    val kind: TmdbKind,
    val title: String,
    val year: Int?,
    val overview: String,
    val poster: String?,
    val savedAt: Long = System.currentTimeMillis(),
    val backdrop: String? = null,
    val runtimeMinutes: Int? = null,
    val detailsLoaded: Boolean = false,
    val originalTitle: String? = null,
    val artworkChecked: Boolean = false,
    val genres: List<String>? = null,
    val score: Double? = null,
    val genreIds: Set<Int> = emptySet(),
    val concert: Boolean = false,
) {
    val shelfCategory = classifyShelf(genreIds, genres, title, originalTitle, concert)
    val identity get() = TmdbIdentity(kind, id)
    val needsDetails get() = System.currentTimeMillis() - savedAt > 30L * 86_400_000 || !detailsLoaded || genres == null || (!artworkChecked && (poster == null || backdrop == null))

    fun json() = JSONObject().put("id", id).put("kind", kind.name).put("title", title)
        .put("year", year).put("overview", overview).put("poster", poster).put("saved", savedAt)
        .put("backdrop", backdrop).put("runtime", runtimeMinutes).put("details", detailsLoaded)
        .put("originalTitle", originalTitle).put("artworkChecked", artworkChecked)
        .put("genres", genres?.let(::JSONArray)).put("score", score)
        .put("genreIds", JSONArray(genreIds)).put("concert", concert)

    companion object {
        fun from(json: JSONObject) = TmdbWork(json.getInt("id"), TmdbKind.valueOf(json.getString("kind")),
            json.getString("title"), json.optInt("year").takeIf { it > 0 }, json.optString("overview"),
            tmdbImagePath(json.stringOrNull("poster")), json.getLong("saved"),
            tmdbImagePath(json.stringOrNull("backdrop")), json.optInt("runtime").takeIf { it > 0 },
            json.optBoolean("details"), json.stringOrNull("originalTitle"), json.optBoolean("artworkChecked"),
            json.optJSONArray("genres")?.let { values -> List(values.length()) { values.getString(it) } },
            json.optDouble("score").takeIf { it in 0.0..10.0 },
            json.optJSONArray("genreIds").ids(), json.optBoolean("concert"))
    }
}

internal fun tmdbLanguage(locale: Locale): String = when {
    locale.language == "zh" -> if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-TW" else "zh-CN"
    else -> "en-US"
}

internal fun normalizeTmdbTitle(value: String) =
    normalizeScreenText(value).trim().replace(Regex("\\s+"), " ").take(180).trimEnd()

internal data class TmdbQuery(
    val kind: TmdbKind,
    val title: String,
    val year: Int?,
    val seasonEpisodes: Map<Int, Int> = emptyMap(),
) {
    fun exactMatches(candidates: List<TmdbWork>, compareYear: Boolean): List<TmdbWork> {
        val key = screenTitleKey(title)
        return candidates.filter { candidate ->
            candidate.kind == kind && (!compareYear || year == null || candidate.year == year) &&
                listOfNotNull(candidate.title, candidate.originalTitle).any { screenTitleKey(it) == key }
        }.distinctBy(TmdbWork::identity)
    }
}

internal fun LibraryWork.tmdbQuery(): TmdbQuery? {
    val kind = when (category) {
        LibraryCategory.Films -> TmdbKind.Movie
        LibraryCategory.Series, LibraryCategory.Anime -> TmdbKind.Tv
        else -> return null
    }
    if (media.none { it.manual != null || it.parsed.confident }) return null
    val normalized = normalizeTmdbTitle(title)
    val key = screenTitleKey(normalized)
    if (key.count(Char::isLetter) < 2) {
        val lettersAndDigits = key.length in 2..4 && key.all(Char::isLetterOrDigit) &&
            key.any(Char::isLetter) && key.any(Char::isDigit)
        if (kind != TmdbKind.Movie || year == null || !(lettersAndDigits || isFractionTitle(normalized))) return null
    }
    val seasonEpisodes = mutableMapOf<Int, Int>()
    if (kind == TmdbKind.Tv) {
        for (item in media) {
            val part = item.parsed.part ?: continue
            val season = part.season ?: continue
            val episode = (part.lastEpisode ?: part.episode)?.takeIf { it > 0 } ?: continue
            seasonEpisodes.merge(season, episode, ::maxOf)
        }
    }
    return TmdbQuery(kind, normalized, year, seasonEpisodes)
}

internal fun tmdbImagePath(path: String?) =
    path?.takeIf { it.matches(Regex("/[A-Za-z0-9_-]{1,100}\\.(?:jpg|png|webp)")) }

internal class TmdbFailure(val status: Int, val retryAfterSeconds: Long? = null) : Exception()

internal data class TmdbEpisode(val name: String?, val runtimeMinutes: Int?, val still: String?)

internal enum class TmdbArt(val widths: List<Int>) {
    Poster(listOf(185, 342, 500)),
    Backdrop(listOf(300, 780, 1280)),
    Still(listOf(92, 185, 300)),
    Profile(listOf(45, 185)),
}

private class TmdbRequestLimits(private val startIntervalMillis: Long) {
    private val active = Semaphore(8)
    private val pacing = Mutex()
    private val retryAt = AtomicLong()
    private var nextStart = 0L

    private fun checkCooldown(now: Long) {
        val remaining = retryAt.get() - now
        if (remaining > 0) throw TmdbFailure(429, (remaining + 999L) / 1000L)
    }

    suspend fun <T> read(request: suspend () -> T): T = active.withPermit {
        pacing.withLock {
            checkCooldown(SystemClock.elapsedRealtime())
            val wait = nextStart - SystemClock.elapsedRealtime()
            if (wait > 0) delay(wait)
            val now = SystemClock.elapsedRealtime()
            checkCooldown(now)
            nextStart = now + startIntervalMillis
        }
        try {
            request()
        } catch (error: TmdbFailure) {
            if (error.status == 429) {
                val until = SystemClock.elapsedRealtime() +
                    (error.retryAfterSeconds ?: 60L).coerceIn(1L, 3600L) * 1000L
                retryAt.accumulateAndGet(until, ::maxOf)
            }
            throw error
        }
    }
}

private val sharedTmdbRequestLimits = TmdbRequestLimits(startIntervalMillis = 40)

internal class TmdbClient private constructor(
    private val limits: TmdbRequestLimits,
    private val read: (URL, String?, Int) -> ByteArray,
) {
    constructor() : this(sharedTmdbRequestLimits, { url, token, maxBytes -> tmdbRead(url, token, maxBytes) })
    constructor(read: (URL, String?, Int) -> ByteArray) : this(TmdbRequestLimits(startIntervalMillis = 0), read)

    fun artwork(path: String, size: Int, type: TmdbArt): ByteArray {
        require(tmdbImagePath(path) != null && size in type.widths)
        return read(URL("${TMDB_IMAGES}w$size$path"), null, 2 * 1024 * 1024)
    }

    fun originalArtwork(path: String): ByteArray {
        require(tmdbImagePath(path) != null)
        return read(URL("${TMDB_IMAGES}original$path"), null, LibraryArtworkStore.MAX_BYTES.toInt())
    }

    suspend fun check(token: String) {
        val images = get("configuration", token).getJSONObject("images")
        check(images.getString("secure_base_url") == TMDB_IMAGES)
    }

    suspend fun search(token: String, kind: TmdbKind, title: String, year: Int?, language: String): List<TmdbWork> {
        return searchPage(token, TmdbQuery(kind, title, year), language).getJSONArray("results").objects()
            .take(20).mapNotNull { work(it, kind) }
    }

    suspend fun match(
        token: String,
        query: TmdbQuery,
        language: String,
        fileDurationSeconds: (suspend () -> Double?)? = null,
    ): TmdbWork? {
        val localized = matchCandidates(token, query, language) ?: return null
        if (localized.isNotEmpty()) return matchTitle(token, query, language, localized,
            fileDurationSeconds = fileDurationSeconds)
        val year = query.year?.takeIf { query.kind == TmdbKind.Movie } ?: return null
        // A filename can use the festival premiere year while TMDB's main date uses the theatrical release.
        val releases = matchCandidates(token, query, language, anyReleaseYear = true) ?: return null
        val match = matchTitle(token, query, language, releases, anyReleaseYear = true) ?: return null
        val countries = get("movie/${match.id}/release_dates", token).optJSONArray("results")
        val confirmed = countries?.objects()?.any { country ->
            country.optJSONArray("release_dates")?.objects()?.any { release ->
                release.optString("release_date").startsWith("$year-")
            } == true
        } == true
        return match.takeIf { confirmed }
    }

    suspend fun correctTvMatch(token: String, query: TmdbQuery, language: String, previous: TmdbIdentity): TmdbSeriesCheck {
        if (query.kind != TmdbKind.Tv || previous.kind != TmdbKind.Tv || query.year == null || query.seasonEpisodes.isEmpty()) {
            return TmdbSeriesCheck.Unresolved
        }
        when (seriesCovers(token, language, previous.id, query.seasonEpisodes)) {
            true -> return TmdbSeriesCheck.Confirmed
            null -> return TmdbSeriesCheck.Unresolved
            false -> Unit
        }
        val replacement = match(token, query, language)?.takeUnless { it.identity == previous }
            ?: return TmdbSeriesCheck.Unresolved
        return if (seriesCovers(token, language, replacement.id, query.seasonEpisodes) == true) {
            TmdbSeriesCheck.Replace(replacement)
        } else TmdbSeriesCheck.Unresolved
    }

    private suspend fun matchTitle(
        token: String,
        query: TmdbQuery,
        language: String,
        localized: List<TmdbWork>,
        anyReleaseYear: Boolean = false,
        fileDurationSeconds: (suspend () -> Double?)? = null,
    ): TmdbWork? {
        val exact = query.exactMatches(localized, compareYear = !anyReleaseYear)
        val canCheckEnglish = language.substringBefore('-') != "en" &&
            query.title.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }
        val checkSeriesCollision = query.kind == TmdbKind.Tv && query.year != null && query.seasonEpisodes.isNotEmpty() &&
            localized.count { it.year == query.year } > exact.size
        if (localized.isEmpty() || !canCheckEnglish || (exact.isNotEmpty() && !checkSeriesCollision)) {
            return matchIdentity(token, query, language, exact, fileDurationSeconds)
        }
        // Search indexes aliases, but each result exposes only a localized name and the original name.
        // The English response can confirm the file title or reveal a localized same-year collision.
        val english = matchCandidates(token, query, "en-US", anyReleaseYear) ?: return null
        val englishExact = query.exactMatches(english, compareYear = !anyReleaseYear)
        val combined = (exact + englishExact).distinctBy(TmdbWork::identity)
        val identity = matchIdentity(token, query, language, combined, fileDurationSeconds)?.identity ?: return null
        return localized.singleOrNull { it.identity == identity && (anyReleaseYear || query.year == null || it.year == query.year) }
    }

    private suspend fun matchIdentity(
        token: String,
        query: TmdbQuery,
        language: String,
        candidates: List<TmdbWork>,
        fileDurationSeconds: (suspend () -> Double?)?,
    ): TmdbWork? {
        if (candidates.size == 1) return candidates.single()
        if (candidates.size !in 2..3) return null
        if (query.kind == TmdbKind.Movie) {
            if (query.year == null) return null
            val duration = fileDurationSeconds?.invoke()?.takeIf { it.isFinite() && it > 0 } ?: return null
            val matching = mutableListOf<TmdbWork>()
            for (candidate in candidates) {
                val runtime = get("movie/${candidate.id}", token).optInt("runtime").takeIf { it > 0 } ?: return null
                if (kotlin.math.abs(runtime * 60.0 - duration) <= 5 * 60) matching += candidate
            }
            return matching.singleOrNull()
        }
        if (query.seasonEpisodes.isEmpty()) return null
        val supported = mutableListOf<TmdbWork>()
        for (candidate in candidates) {
            val covers = seriesCovers(token, language, candidate.id, query.seasonEpisodes) ?: return null
            if (covers) supported += candidate
        }
        return supported.singleOrNull()
    }

    private suspend fun seriesCovers(token: String, language: String, id: Int, episodes: Map<Int, Int>): Boolean? {
        val seasons = get("tv/$id", token, listOf("language" to language))
            .optJSONArray("seasons")?.objects()?.takeUnless { it.isEmpty() } ?: return null
        val counts = seasons.associate { season ->
            val number = season.optInt("season_number", -1).takeIf { it >= 0 } ?: return null
            val count = season.optInt("episode_count", -1).takeIf { it >= 0 } ?: return null
            number to count
        }
        return episodes.all { (season, episode) -> (counts[season] ?: 0) >= episode }
    }

    private suspend fun matchCandidates(
        token: String,
        query: TmdbQuery,
        language: String,
        anyReleaseYear: Boolean = false,
    ): List<TmdbWork>? {
        val page = searchPage(token, query, language, anyReleaseYear)
        val candidates = page.getJSONArray("results")
        // A first-page candidate cannot establish uniqueness when other results were omitted.
        if (page.optInt("total_pages", 1) > 1 || page.optInt("total_results", candidates.length()) > candidates.length()) return null
        return candidates.objects().mapNotNull { work(it, query.kind) }
    }

    private suspend fun searchPage(
        token: String,
        request: TmdbQuery,
        language: String,
        anyReleaseYear: Boolean = false,
    ): JSONObject {
        val (kind, title, year) = request
        val query = normalizeTmdbTitle(title)
        require(query.isNotEmpty())
        val options = mutableListOf("query" to query, "language" to language, "include_adult" to "false")
        year?.let {
            val yearParameter = when {
                anyReleaseYear -> "year"
                kind == TmdbKind.Movie -> "primary_release_year"
                else -> "first_air_date_year"
            }
            options += yearParameter to it.toString()
        }
        return get("search/${kind.endpoint}", token, options)
    }

    suspend fun details(token: String, identity: TmdbIdentity, language: String): TmdbWork? {
        require(identity.id > 0)
        val path = "${identity.kind.endpoint}/${identity.id}"
        val result = get(path, token, listOf("language" to language, "append_to_response" to "keywords"))
        val resolved = work(result, identity.kind)?.takeIf { it.identity == identity }
            ?.copy(detailsLoaded = true, genres = result.optJSONArray("genres")?.objects().orEmpty()
                .mapNotNull { it.stringOrNull("name")?.trim()?.take(80)?.takeIf(String::isNotBlank) }.distinct())
            ?: return null
        if (resolved.poster != null && resolved.backdrop != null) return resolved.copy(artworkChecked = true)
        val images = try {
            get("$path/images", token, imageOptions(language))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return resolved
        }
        fun fallback(key: String) = images.optJSONArray(key)?.objects()?.firstNotNullOfOrNull {
            tmdbImagePath(it.stringOrNull("file_path"))
        }
        return resolved.copy(artworkChecked = true,
            poster = resolved.poster ?: fallback("posters"), backdrop = resolved.backdrop ?: fallback("backdrops"))
    }

    suspend fun season(token: String, work: TmdbIdentity, season: Int, language: String): Map<Int, TmdbEpisode> {
        require(work.kind == TmdbKind.Tv && work.id > 0 && season >= 0)
        return get("tv/${work.id}/season/$season", token, listOf("language" to language))
            .getJSONArray("episodes").objects().mapNotNull {
                val episode = it.optInt("episode_number").takeIf { number -> number > 0 } ?: return@mapNotNull null
                episode to TmdbEpisode(it.optString("name").trim().take(240).takeIf(String::isNotEmpty),
                    it.optInt("runtime").takeIf { minutes -> minutes > 0 }, tmdbImagePath(it.stringOrNull("still_path")))
            }.toMap()
    }

    suspend fun richDetails(token: String, identity: TmdbIdentity, language: String): JSONObject {
        require(identity.id > 0)
        val appended = if (identity.kind == TmdbKind.Movie) "credits,images,release_dates"
            else "aggregate_credits,images,content_ratings"
        return get("${identity.kind.endpoint}/${identity.id}", token, imageOptions(language) +
            ("append_to_response" to appended), maxBytes = 4 * 1024 * 1024)
    }

    suspend fun workImages(token: String, identity: TmdbIdentity, language: String): JSONObject {
        require(identity.id > 0)
        return get("${identity.kind.endpoint}/${identity.id}/images", token, imageOptions(language),
            maxBytes = 3 * 1024 * 1024)
    }

    suspend fun person(token: String, id: Int, language: String): JSONObject {
        require(id > 0)
        return get("person/$id", token, listOf("language" to language, "append_to_response" to "combined_credits"),
            maxBytes = 2 * 1024 * 1024)
    }

    suspend fun episodeImages(token: String, identity: TmdbIdentity, season: Int, episode: Int): JSONObject {
        require(identity.kind == TmdbKind.Tv && identity.id > 0 && season >= 0 && episode > 0)
        return get("tv/${identity.id}/season/$season/episode/$episode/images", token)
    }

    private fun imageOptions(language: String) = listOf("language" to language,
        "include_image_language" to listOf(language.substringBefore('-'), "en", "null").distinct().joinToString(","))

    private fun work(value: JSONObject, kind: TmdbKind): TmdbWork? {
        val date = if (kind == TmdbKind.Movie) "release_date" else "first_air_date"
        val label = if (kind == TmdbKind.Movie) "title" else "name"
        val original = if (kind == TmdbKind.Movie) "original_title" else "original_name"
        val id = value.optInt("id").takeIf { it > 0 } ?: return null
        val title = value.optString(label).ifBlank { value.optString(original) }.trim().take(240)
        if (title.isEmpty() || value.optBoolean("adult")) return null
        val genres = (value.optJSONArray("genres") ?: value.optJSONArray("genre_ids")).ids()
        return TmdbWork(id, kind, title, value.optString(date).take(4).toIntOrNull(),
            value.optString("overview").take(4000), tmdbImagePath(value.stringOrNull("poster_path")),
            backdrop = tmdbImagePath(value.stringOrNull("backdrop_path")),
            runtimeMinutes = value.optInt("runtime").takeIf { it > 0 },
            originalTitle = value.optString(original).trim().take(240).takeIf(String::isNotEmpty),
            genreIds = genres,
            concert = value.optJSONObject("keywords")?.let { keywords ->
                (keywords.optJSONArray("keywords") ?: keywords.optJSONArray("results"))?.objects()
                    ?.any { concertKeyword(it.optString("name"), 10402 in genres) }
            } == true,
            score = value.optDouble("vote_average").takeIf { value.optInt("vote_count") > 0 && it in 0.0..10.0 })
    }

    private suspend fun get(path: String, token: String, query: List<Pair<String, String>> = emptyList(),
                            maxBytes: Int = 1024 * 1024): JSONObject = limits.read {
        require(validTmdbToken(token))
        val url = Uri.parse("https://api.themoviedb.org/3/$path").buildUpon()
        query.forEach { (key, value) -> url.appendQueryParameter(key, value) }
        runInterruptible(Dispatchers.IO) { JSONObject(read(URL(url.toString()), token, maxBytes).decodeToString()) }
    }
}

internal const val TMDB_IMAGES = "https://image.tmdb.org/t/p/"

internal fun tmdbRead(
    url: URL,
    token: String?,
    maxBytes: Int,
    timeoutMillis: Int = 6000,
    open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): ByteArray {
    require(url.protocol == "https" && url.port == -1 && url.userInfo == null)
    require(url.host == if (token == null) "image.tmdb.org" else "api.themoviedb.org")
    val connection = open(url).apply {
        instanceFollowRedirects = false
        useCaches = false
        connectTimeout = timeoutMillis
        readTimeout = timeoutMillis
        if (token != null) {
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
        }
    }
    try {
        val status = connection.responseCode
        if (status != HttpURLConnection.HTTP_OK) {
            throw TmdbFailure(status, connection.getHeaderField("Retry-After")?.toLongOrNull())
        }
        check(connection.contentLength <= maxBytes)
        val output = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                check(output.size() <= maxBytes - size)
                output.write(buffer, 0, size)
            }
        }
        return output.toByteArray()
    } finally {
        connection.disconnect()
    }
}

internal class TmdbCatalog(
    context: Context,
    packagedToken: String = context.getString(R.string.tmdb_app_read_token),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val directory = File(context.noBackupFilesDir, "tmdb")
    private val encrypted = AtomicFile(File(directory, "read-token"))
    private val defaults = TmdbCredentialDefaults(directory, packagedToken)
    @Volatile private var sourceSnapshot: Pair<Int, TmdbCredentialSource>? = null
    private val alias = "${context.packageName}.tmdb.${digestKey(directory.absolutePath)}"
    private val db = LibraryDatabase.get(context)
    private fun rows(owner: String) = db.records(owner,"tmdb") { rows ->
        val prefix = digestKey("tmdb",owner) + "-"
        directory.legacyRecords().filter { it.name.startsWith(prefix) }.onEach { file ->
            val section = file.nameWithoutExtension.removePrefix(prefix)
            val entries = file.legacyObject()
            for (id in entries.keys()) {
                val body = entries.getJSONObject(id)
                rows.put(section,id,body,if (section == "links") TmdbIdentity.from(body).key else null)
                if (section.startsWith("rich-")) body.optJSONObject("document")?.let {
                    rows.indexCredits(section.removePrefix("rich-"),id,it)
                }
            }
        }
    }

    val hasApplicationToken get() = defaults.available
    val applicationTokenEnabled get() = defaults.enabled
    fun credentialSource(includePaused: Boolean = false): TmdbCredentialSource {
        if (includePaused) return defaults.source(encrypted.baseFile.isFile, includePaused = true)
        val epoch = revision.value
        sourceSnapshot?.takeIf { it.first == epoch }?.let { return it.second }
        // Rendering needs only credential availability. Cache it separately from JSON and Keystore I/O.
        return defaults.source(encrypted.baseFile.isFile).also { sourceSnapshot = epoch to it }
    }
    fun hasToken() = credentialSource() != TmdbCredentialSource.Local

    fun setApplicationTokenEnabled(enabled: Boolean) = synchronized(lock) {
        if (defaults.setEnabled(enabled)) connectionChanged()
    }

    fun token(includePaused: Boolean = false): String? = synchronized(lock) {
        defaults.resolve(encrypted.baseFile.isFile, includePaused, ::readCustomToken)
    }

    private fun readCustomToken(): String? {
        val key = keys().getKey(alias, null) as? SecretKey ?: return null
        val stored = encrypted.readFully()
        check(stored.size in 29..4124)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, stored, 0, 12))
        val plain = cipher.doFinal(stored, 12, stored.size - 12)
        return try { plain.decodeToString().takeIf(::validTmdbToken) } finally { plain.fill(0) }
    }

    fun save(token: String) = synchronized(lock) {
        check(!hasApplicationToken)
        require(validTmdbToken(token))
        val key = keys().getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        check(cipher.iv.size == 12)
        val plain = token.encodeToByteArray()
        try {
            directory.mkdirs()
            val output = encrypted.startWrite()
            try {
                output.write(cipher.iv)
                output.write(cipher.doFinal(plain))
                encrypted.finishWrite(output)
            } catch (error: Exception) {
                encrypted.failWrite(output)
                throw error
            }
        } finally {
            plain.fill(0)
        }
        connectionChanged()
    }

    fun clearCustomToken() = synchronized(lock) {
        if (encrypted.baseFile.isFile) {
            try { deleteCustomToken() } finally { connectionChanged() }
        }
    }

    fun library(owner: String, language: String, files: Set<String>? = null): TmdbLibraryCache = synchronized(lock) {
        val records = readLinks(owner, files)
        val links = records.mapValues { it.value.identity }
        val keys = files?.let { links.values.map { it.key }.distinct() }
        fun <T : Any> read(section: String, decode: (JSONObject) -> T): Map<String, T> =
            if (keys == null) rows(owner).cached(section, decode)
            else rows(owner).texts(section, keys).mapValues { decode(JSONObject(it.value)) }
        val works = read(language, TmdbWork::from)
        TmdbLibraryCache(links, links.mapNotNull { (id, reference) ->
            works[reference.key]?.let { id to it }
        }.toMap(), read("artwork", TmdbWorkArtwork::from), records.filterValues { !it.automatic }.keys,
            records.filterValues(TmdbLink::checkedSeries).keys)
    }

    fun personalSections(owner: String): List<PersonalSection> = listOf(
        libraryRecordSection("tmdb-matches", lock, { rows(owner) }, "links", validate = { id, value ->
            val identity = TmdbIdentity.from(value)
            require(personalLibraryFileId.matches(id) && identity.id > 0 && sameRecord(identity.json(), value))
        }, project = { decodeLink(it).takeUnless(TmdbLink::automatic)?.identity?.json() }, write = { id, value ->
            if (value == null) remove("links", id) else link(id, TmdbLink(TmdbIdentity.from(value)))
        }),
        libraryRecordSection("tmdb-artwork", lock, { rows(owner) }, "artwork", validate = { id, value ->
            val selection = TmdbWorkArtwork.from(value)
            require(personalTmdbKey.matches(id) && selection != TmdbWorkArtwork() && sameRecord(selection.json(), value))
        }, project = { TmdbWorkArtwork.from(it).takeUnless { art -> art == TmdbWorkArtwork() }?.json() }),
    )

    fun artwork(owner: String, identity: TmdbIdentity, choice: TmdbWorkArtwork, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch || !rows(owner).hasTarget("links",identity.key)) return@synchronized false
        val previous = rows(owner).get("artwork", identity.key)?.let(TmdbWorkArtwork::from) ?: TmdbWorkArtwork()
        if (previous == choice) return@synchronized true
        if (choice == TmdbWorkArtwork()) rows(owner).remove("artwork",identity.key)
        else rows(owner).put("artwork",identity.key,choice.json())
        PersonalChanges.notify(owner, "media-library/tmdb-artwork")
        true
    }

    fun document(owner: String, language: String, key: String, epoch: Int): JSONObject? = synchronized(lock) {
        if (revision.value != epoch) return@synchronized null
        rows(owner).get("rich-$language",key)?.optJSONObject("document")
    }

    fun documentFresh(owner: String, language: String, key: String): Boolean =
        (rows(owner).get("rich-$language",key)?.optLong("saved") ?: 0L) >= now() - 7L * 86_400_000

    fun saveDocument(owner: String, language: String, key: String, value: JSONObject, epoch: Int) = synchronized(lock) {
        if (revision.value != epoch || value.toString().length > 256_000) return@synchronized
        rows(owner).edit {
            put("rich-$language",key,JSONObject().put("saved",now()).put("document",value))
            indexCredits(language,key,value)
        }
    }

    private fun LibraryRecords.indexCredits(language: String, key: String, document: JSONObject) {
        if (!key.startsWith("work-")) return
        val kind = TmdbKind.entries.firstOrNull { key.startsWith("work-${it.endpoint}:") } ?: return
        val identity = TmdbIdentity(kind,key.substringAfter(':').toIntOrNull() ?: return)
        val credits = runCatching { TmdbDetails.from(identity,document).credits }.getOrNull() ?: return
        put("credits-$language",identity.key,JSONObject().put("names",org.json.JSONArray(credits.map { it.name })))
    }

    fun credits(owner: String, language: String) = synchronized(lock) {
        rows(owner).cached("credits-$language") { row ->
            row.getJSONArray("names").let { names -> List(names.length(),names::getString) }
        }
    }

    private fun decodeLink(json: JSONObject): TmdbLink {
        val identity = TmdbIdentity.from(json)
        val automatic = json.optBoolean("automatic")
        return TmdbLink(identity,automatic,automatic && identity.kind == TmdbKind.Tv && json.optBoolean("checkedSeries"))
    }

    private fun readLinks(owner: String, ids: Set<String>? = null) =
        if (ids == null) rows(owner).cached("links",::decodeLink)
        else rows(owner).texts("links",ids).mapValues { decodeLink(JSONObject(it.value)) }

    private fun LibraryRecords.link(id: String, link: TmdbLink) = put("links",id,link.json(),link.identity.key)

    fun bind(owner: String, language: String, ids: Set<String>, work: TmdbWork?, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch) return@synchronized false
        val previous = readLinks(owner, ids)
        val changed = ids.any { id -> previous[id]?.takeUnless(TmdbLink::automatic)?.identity != work?.identity }
        rows(owner).edit {
            if (work == null) ids.forEach { remove("links",it) }
            else {
                saveCache(owner,language,work)
                ids.forEach { link(it,TmdbLink(work.identity)) }
            }
        }
        if (changed) PersonalChanges.notify(owner, "media-library/tmdb-matches")
        true
    }

    fun bindAutomatic(
        owner: String,
        language: String,
        ids: Set<String>,
        work: TmdbWork,
        epoch: Int,
        replacing: TmdbIdentity? = null,
        checkedSeries: Boolean = false,
    ): Boolean = synchronized(lock) {
        if (revision.value != epoch || ids.isEmpty()) return@synchronized false
        val existing = readLinks(owner,ids).values
        val expected = if (replacing == null) existing.isEmpty()
            else existing.isNotEmpty() && existing.all { it.automatic && it.identity == replacing }
        if (!expected) return@synchronized false
        rows(owner).edit {
            saveCache(owner,language,work)
            val value = TmdbLink(work.identity,automatic = true,checkedSeries = checkedSeries && work.kind == TmdbKind.Tv)
            ids.forEach { link(it,value) }
        }
        true
    }

    fun markAutomaticSeriesChecked(owner: String, ids: Set<String>, prior: TmdbIdentity, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch || ids.isEmpty() || prior.kind != TmdbKind.Tv) return@synchronized false
        val existing = readLinks(owner,ids)
        if (existing.isEmpty() || existing.values.any { !it.automatic || it.identity != prior }) return@synchronized false
        rows(owner).edit {
            existing.forEach { (id,value) -> if (!value.checkedSeries) link(id,value.copy(checkedSeries = true)) }
        }
        true
    }

    fun removeAutomatic(owner: String, ids: Set<String>) = synchronized(lock) {
        val automatic = readLinks(owner,ids).filterValues { it.automatic }
        rows(owner).edit { automatic.keys.forEach { remove("links",it) } }
    }

    fun refresh(owner: String, language: String, work: TmdbWork, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch || !rows(owner).hasTarget("links",work.identity.key)) return@synchronized false
        saveCache(owner, language, work)
        true
    }

    private fun saveCache(owner: String, language: String, work: TmdbWork) {
        val previous = rows(owner).get(language,work.identity.key)?.let(TmdbWork::from)
        val preferred = previous?.takeIf { it.detailsLoaded && !work.detailsLoaded } ?: work
        val other = if (preferred === work) previous else work
        val merged = preferred.copy(savedAt = now(), poster = preferred.poster ?: other?.poster,
            backdrop = preferred.backdrop ?: other?.backdrop, genres = preferred.genres ?: other?.genres,
            genreIds = preferred.genreIds.ifEmpty { other?.genreIds.orEmpty() },
            score = preferred.score ?: other?.score)
        rows(owner).put(language,work.identity.key,merged.json())
    }

    fun forget(owner: String) = synchronized(lock) {
        db.clear("tmdb",owner)
        val prefix = "${digestKey("tmdb", owner)}-"
        directory.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach(File::delete)
        TmdbArtwork.clear()
    }

    fun clear() = synchronized(lock) {
        defaults.setEnabled(false)
        try {
            deleteCustomToken()
            clearRecords(keepAutomatic = false)
        } finally {
            connectionChanged()
        }
    }

    fun clearCache(owner: String? = null) = synchronized(lock) {
        try { clearRecords(keepAutomatic = true, owner = owner) } finally { connectionChanged() }
    }

    private fun clearRecords(keepAutomatic: Boolean, owner: String? = null) {
        if (!keepAutomatic) {
            for (account in owner?.let { listOf(it) } ?: db.owners("tmdb", "links")) {
                val automatic = readLinks(account).filterValues(TmdbLink::automatic).keys
                rows(account).edit { automatic.forEach { remove("links", it) } }
            }
        }
        db.clear("tmdb", owner, setOf("links", "artwork"))
        val prefix = owner?.let { "${digestKey("tmdb", it)}-" }
        for (file in directory.legacyRecords()) {
            if (prefix != null && !file.name.startsWith(prefix)) continue
            when {
                file.nameWithoutExtension.endsWith("-artwork") -> continue
                file.nameWithoutExtension.endsWith("-links") -> if (!keepAutomatic) {
                    val entries = file.legacyObject()
                    val automatic = entries.keys().asSequence().filter { entries.getJSONObject(it).optBoolean("automatic") }.toList()
                    if (automatic.isNotEmpty()) {
                        automatic.forEach(entries::remove)
                        writeAtomic(file, entries)
                    }
                }
                else -> AtomicFile(file).delete()
            }
        }
    }

    private fun deleteCustomToken() {
        encrypted.delete()
        check(!encrypted.baseFile.exists())
        keys().deleteEntry(alias)
    }

    private fun connectionChanged() {
        TmdbArtwork.clear()
        revision.value++
    }

    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    companion object {
        private val lock = Any()
        val revision = MutableStateFlow(0)
    }
}
