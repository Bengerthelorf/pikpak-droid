package com.snaix.pikpak

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
)

private data class TmdbLink(val identity: TmdbIdentity, val automatic: Boolean = false) {
    fun json() = identity.json().put("automatic", automatic)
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
) {
    val identity get() = TmdbIdentity(kind, id)
    val needsDetails get() = !detailsLoaded || genres == null || (!artworkChecked && (poster == null || backdrop == null))

    fun json() = JSONObject().put("id", id).put("kind", kind.name).put("title", title)
        .put("year", year).put("overview", overview).put("poster", poster).put("saved", savedAt)
        .put("backdrop", backdrop).put("runtime", runtimeMinutes).put("details", detailsLoaded)
        .put("originalTitle", originalTitle).put("artworkChecked", artworkChecked)
        .put("genres", genres?.let(::JSONArray)).put("score", score)

    companion object {
        fun from(json: JSONObject) = TmdbWork(json.getInt("id"), TmdbKind.valueOf(json.getString("kind")),
            json.getString("title"), json.optInt("year").takeIf { it > 0 }, json.optString("overview"),
            tmdbImagePath(json.stringOrNull("poster")), json.getLong("saved"),
            tmdbImagePath(json.stringOrNull("backdrop")), json.optInt("runtime").takeIf { it > 0 },
            json.optBoolean("details"), json.stringOrNull("originalTitle"), json.optBoolean("artworkChecked"),
            json.optJSONArray("genres")?.let { values -> List(values.length()) { values.getString(it) } },
            json.optDouble("score").takeIf { it in 0.0..10.0 })
    }
}

internal fun tmdbLanguage(locale: Locale): String = when {
    locale.language == "zh" -> if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-TW" else "zh-CN"
    else -> "en-US"
}

internal fun normalizeTmdbTitle(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFKC).trim().replace(Regex("\\s+"), " ").take(180).trimEnd()

internal data class TmdbQuery(val kind: TmdbKind, val title: String, val year: Int?) {
    fun exactMatch(candidates: List<TmdbWork>): TmdbWork? {
        val key = screenTitleKey(title)
        return candidates.filter { candidate ->
            candidate.kind == kind && (year == null || candidate.year == year) &&
                listOfNotNull(candidate.title, candidate.originalTitle).any { screenTitleKey(it) == key }
        }.distinctBy(TmdbWork::identity).singleOrNull()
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
    if (key.count(Char::isLetter) < 2) return null
    return TmdbQuery(kind, normalized, year)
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

internal class TmdbClient(
    private val read: (URL, String?, Int) -> ByteArray = { url, token, maxBytes -> tmdbRead(url, token, maxBytes) },
) {
    private val metadata = Semaphore(3)
    private val retryAt = AtomicLong()

    fun artwork(path: String, size: Int, type: TmdbArt): ByteArray {
        require(tmdbImagePath(path) != null && size in type.widths)
        return read(URL("${TMDB_IMAGES}w$size$path"), null, 2 * 1024 * 1024)
    }

    suspend fun check(token: String) {
        val images = get("configuration", token).getJSONObject("images")
        check(images.getString("secure_base_url") == TMDB_IMAGES)
    }

    suspend fun search(token: String, kind: TmdbKind, title: String, year: Int?, language: String): List<TmdbWork> {
        return searchPage(token, TmdbQuery(kind, title, year), language).getJSONArray("results").objects()
            .take(20).mapNotNull { work(it, kind) }
    }

    suspend fun match(token: String, query: TmdbQuery, language: String): TmdbWork? {
        val page = searchPage(token, query, language)
        val candidates = page.getJSONArray("results")
        // A first-page candidate cannot establish uniqueness when other results were omitted.
        if (page.optInt("total_pages", 1) > 1 || page.optInt("total_results", candidates.length()) > candidates.length()) return null
        return query.exactMatch(candidates.objects().mapNotNull { work(it, query.kind) })
    }

    private suspend fun searchPage(token: String, request: TmdbQuery, language: String): JSONObject {
        val (kind, title, year) = request
        val query = normalizeTmdbTitle(title)
        require(query.isNotEmpty())
        val options = mutableListOf("query" to query, "language" to language, "include_adult" to "false")
        year?.let { options += (if (kind == TmdbKind.Movie) "primary_release_year" else "first_air_date_year") to it.toString() }
        return get("search/${kind.endpoint}", token, options)
    }

    suspend fun details(token: String, identity: TmdbIdentity, language: String): TmdbWork? {
        require(identity.id > 0)
        val path = "${identity.kind.endpoint}/${identity.id}"
        val result = get(path, token, listOf("language" to language))
        val resolved = work(result, identity.kind)?.takeIf { it.identity == identity }
            ?.copy(detailsLoaded = true, genres = result.optJSONArray("genres")?.objects().orEmpty()
                .mapNotNull { it.stringOrNull("name")?.trim()?.take(80)?.takeIf(String::isNotBlank) }.distinct())
            ?: return null
        if (resolved.poster != null && resolved.backdrop != null) return resolved.copy(artworkChecked = true)
        val locale = language.substringBefore('-')
        val imageLanguages = listOf(locale, "en", "null").distinct().joinToString(",")
        val images = try {
            get("$path/images", token, listOf("language" to language, "include_image_language" to imageLanguages))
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
        return TmdbWork(id, kind, title, value.optString(date).take(4).toIntOrNull(),
            value.optString("overview").take(4000), tmdbImagePath(value.stringOrNull("poster_path")),
            backdrop = tmdbImagePath(value.stringOrNull("backdrop_path")),
            runtimeMinutes = value.optInt("runtime").takeIf { it > 0 },
            originalTitle = value.optString(original).trim().take(240).takeIf(String::isNotEmpty),
            score = value.optDouble("vote_average").takeIf { value.optInt("vote_count") > 0 && it in 0.0..10.0 })
    }

    private suspend fun get(path: String, token: String, query: List<Pair<String, String>> = emptyList(),
                            maxBytes: Int = 1024 * 1024): JSONObject = metadata.withPermit {
        if (android.os.SystemClock.elapsedRealtime() < retryAt.get()) throw TmdbFailure(429)
        require(validTmdbToken(token))
        val url = Uri.parse("https://api.themoviedb.org/3/$path").buildUpon()
        query.forEach { (key, value) -> url.appendQueryParameter(key, value) }
        try {
            runInterruptible(Dispatchers.IO) { JSONObject(read(URL(url.toString()), token, maxBytes).decodeToString()) }
        } catch (error: TmdbFailure) {
            if (error.status == 429) {
                val until = android.os.SystemClock.elapsedRealtime() +
                    (error.retryAfterSeconds ?: 60L).coerceIn(1L, 3600L) * 1000L
                retryAt.accumulateAndGet(until, ::maxOf)
            }
            throw error
        }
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
    private fun file(owner: String, section: String) =
        AtomicFile(File(directory, "${digestKey("tmdb", owner)}-$section.json"))

    val hasApplicationToken get() = defaults.available
    val applicationTokenEnabled get() = synchronized(lock) { defaults.enabled }

    fun credentialSource(): TmdbCredentialSource {
        val epoch = revision.value
        sourceSnapshot?.takeIf { it.first == epoch }?.let { return it.second }
        // Rendering needs only credential availability. Cache it separately from JSON and Keystore I/O.
        return defaults.source(encrypted.baseFile.isFile).also { sourceSnapshot = epoch to it }
    }
    fun hasToken() = credentialSource() != TmdbCredentialSource.Local

    fun setApplicationTokenEnabled(enabled: Boolean) = synchronized(lock) {
        if (defaults.setEnabled(enabled)) connectionChanged()
    }

    fun token(): String? = synchronized(lock) {
        defaults.resolve(encrypted.baseFile.isFile, ::readCustomToken)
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

    fun library(owner: String, language: String): TmdbLibraryCache = synchronized(lock) {
        val records = readLinks(owner)
        val links = records.mapValues { it.value.identity }
        val works = readCache(owner, language)
        TmdbLibraryCache(links, links.mapNotNull { (id, reference) ->
            works[reference.key]?.let { id to it }
        }.toMap(), read(file(owner, "artwork"), TmdbWorkArtwork::from), records.filterValues { !it.automatic }.keys)
    }

    fun artwork(owner: String, identity: TmdbIdentity, choice: TmdbWorkArtwork, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch || readLinks(owner).values.none { it.identity == identity }) return@synchronized false
        val cache = file(owner, "artwork")
        val records = read(cache, TmdbWorkArtwork::from).toMutableMap()
        if (choice == TmdbWorkArtwork()) records.remove(identity.key) else records[identity.key] = choice
        write(cache, records.mapValues { it.value.json() })
        true
    }

    fun document(owner: String, language: String, key: String, epoch: Int): JSONObject? = synchronized(lock) {
        if (revision.value != epoch) return@synchronized null
        readDocuments(owner, language)[key]?.optJSONObject("document")
    }

    fun saveDocument(owner: String, language: String, key: String, value: JSONObject, epoch: Int) = synchronized(lock) {
        if (revision.value != epoch || value.toString().length > 256_000) return@synchronized
        val records = readDocuments(owner, language) + (key to JSONObject().put("saved", now()).put("document", value))
        write(file(owner, "rich-$language"), records.entries.sortedByDescending { it.value.optLong("saved") }
            .take(18).associate { it.key to it.value })
    }

    private fun readDocuments(owner: String, language: String): Map<String, JSONObject> {
        val expiry = now() - 7L * 24 * 60 * 60 * 1000
        return read(file(owner, "rich-$language")) { it.takeIf { entry -> entry.optLong("saved") >= expiry } }
    }

    private fun readLinks(owner: String): Map<String, TmdbLink> =
        read(file(owner, "links")) { json ->
            TmdbIdentity.from(json).takeIf { it.id > 0 }?.let { TmdbLink(it, json.optBoolean("automatic")) }
        }

    private fun readCache(owner: String, language: String): Map<String, TmdbWork> {
        val cache = file(owner, language)
        val expiry = now() - 30L * 24 * 60 * 60 * 1000
        val records = read(cache, TmdbWork::from)
        val fresh = records.filterValues { it.savedAt >= expiry }
        if (fresh.size != records.size) write(cache, fresh.mapValues { it.value.json() })
        return fresh
    }

    fun bind(owner: String, language: String, ids: Set<String>, work: TmdbWork?, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch) return@synchronized false
        val next = readLinks(owner).toMutableMap()
        if (work == null) next.keys.removeAll(ids)
        else {
            saveCache(owner, language, work)
            ids.forEach { next[it] = TmdbLink(work.identity) }
        }
        write(file(owner, "links"), next.mapValues { it.value.json() })
        true
    }

    fun bindAutomatic(owner: String, language: String, ids: Set<String>, work: TmdbWork, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch || ids.isEmpty()) return@synchronized false
        val next = readLinks(owner).toMutableMap()
        if (ids.any(next::containsKey)) return@synchronized false
        saveCache(owner, language, work)
        ids.forEach { next[it] = TmdbLink(work.identity, automatic = true) }
        write(file(owner, "links"), next.mapValues { it.value.json() })
        true
    }

    fun removeAutomatic(owner: String, ids: Set<String>) = synchronized(lock) {
        val links = readLinks(owner)
        val kept = links.filterNot { (id, link) -> id in ids && link.automatic }
        if (kept.size != links.size) write(file(owner, "links"), kept.mapValues { it.value.json() })
    }

    fun refresh(owner: String, language: String, work: TmdbWork, epoch: Int): Boolean = synchronized(lock) {
        if (revision.value != epoch || readLinks(owner).values.none { it.identity == work.identity }) return@synchronized false
        saveCache(owner, language, work)
        true
    }

    private fun saveCache(owner: String, language: String, work: TmdbWork) {
        val next = readCache(owner, language).toMutableMap()
        val previous = next[work.identity.key]
        val preferred = previous?.takeIf { it.detailsLoaded && !work.detailsLoaded } ?: work
        val other = if (preferred === work) previous else work
        next[work.identity.key] = preferred.copy(savedAt = now(), poster = preferred.poster ?: other?.poster,
            backdrop = preferred.backdrop ?: other?.backdrop, genres = preferred.genres ?: other?.genres,
            score = preferred.score ?: other?.score)
        write(file(owner, language), next.entries.sortedByDescending { it.value.savedAt }.take(256)
            .associate { it.key to it.value.json() })
    }

    fun forget(owner: String) = synchronized(lock) {
        val prefix = "${digestKey("tmdb", owner)}-"
        directory.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach(File::delete)
        TmdbArtwork.clear()
    }

    fun clear() = synchronized(lock) {
        defaults.setEnabled(false)
        try {
            deleteCustomToken()
            clearRecords(keepLinks = false)
        } finally {
            connectionChanged()
        }
    }

    fun clearCache() = synchronized(lock) {
        try { clearRecords(keepLinks = true) } finally { connectionChanged() }
    }

    private fun clearRecords(keepLinks: Boolean) {
        directory.listFiles()?.filter { entry ->
            ".json" in entry.name && (!keepLinks || entry.name.substringBefore(".json").let {
                !it.endsWith("-links") && !it.endsWith("-artwork")
            })
        }?.forEach { check(it.delete()) }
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
    private fun <T : Any> read(cache: AtomicFile, entry: (JSONObject) -> T?): Map<String, T> {
        if (!cache.baseFile.isFile) return emptyMap()
        val selected = runCatching { JSONObject(cache.readFully().decodeToString()) }.getOrNull() ?: return emptyMap()
        return selected.keys().asSequence().mapNotNull { id ->
            runCatching { entry(selected.getJSONObject(id)) }.getOrNull()?.let { id to it }
        }.toMap()
    }

    private fun write(cache: AtomicFile, records: Map<String, JSONObject>) {
        if (records.isEmpty()) cache.delete()
        else {
            directory.mkdirs()
            writeAtomic(cache.baseFile, JSONObject().apply { records.forEach { (id, value) -> put(id, value) } })
        }
    }

    companion object {
        private val lock = Any()
        val revision = MutableStateFlow(0)
    }
}
