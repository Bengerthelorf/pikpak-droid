package com.snaix.pikpak.library.metatube

import android.content.Context
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.sync.libraryRecordSection
import com.snaix.pikpak.sync.sameRecord
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.AdultLibraryMetadata
import com.snaix.pikpak.library.LibraryNsfwBinding
import com.snaix.pikpak.library.LibraryWork
import com.snaix.pikpak.library.cache.ProviderRecords
import com.snaix.pikpak.library.metadata.AdultArtwork
import com.snaix.pikpak.library.metadata.LibraryLookup
import com.snaix.pikpak.library.metadata.LibraryMetadataProvider
import com.snaix.pikpak.library.metadata.LibraryMetadataRequests
import com.snaix.pikpak.library.theporndb.retryAfter
import com.snaix.pikpak.settings.DeviceSites
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.workspace.mediaExtension
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.text.Normalizer
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject

internal data class MetaTubeConnection(
    val endpoint: Uri, val token: String?, val sources: Set<DeviceSource> = emptySet(),
    val remote: Boolean = sources.isEmpty(),
    val sites: DeviceSites = DeviceSites(),
    val nativeActors: Boolean = false,
    val parallelSites: Boolean = false,
) {
    val device get() = sources.isNotEmpty()

    // Automatic matching can stop at the first verified result and isolate failures by site.
    // Manual searches still collect all candidates.
    fun automaticClients(): Map<DeviceSource?, MetaTubeClient> = buildMap {
        for (site in sources) {
            put(site, MetaTubeClient(copy(token = null, sources = setOf(site), remote = false)))
        }
        if (remote) put(null, MetaTubeClient(copy(sources = emptySet())))
    }
    init { require(remote || (device && token == null)) }
    override fun toString() = "MetaTubeConnection"
}

internal fun metaTubeEndpoint(raw: String): Uri? {
    val value = raw.trim().takeIf { it.length in 1..2048 } ?: return null
    val parsed = runCatching { URI(value) }.getOrNull() ?: return null
    if (!parsed.scheme.equals("https", ignoreCase = true) || parsed.host.isNullOrBlank() ||
        parsed.rawUserInfo != null || parsed.rawQuery != null || parsed.rawFragment != null ||
        parsed.port != -1 && parsed.port !in 1..65535 || parsed.normalize().rawPath != parsed.rawPath) return null
    return Uri.parse(parsed.toASCIIString().trimEnd('/')).normalizeScheme()
}

internal fun validMetaTubeToken(raw: String) = raw.length <= 1024 && raw.all { it in '!'..'~' }

private val dash = Regex("""[‐‑‒–—−_]""")
private const val DATE_CODE = "[0-9]{6}[ -][0-9]{3,5}"
private const val FC2_CODE = "FC2(?:[ -]?PPV)?[ -]?[0-9]{3,9}"
// Leave a date pair intact when it follows a site prefix such as caribpr-050511 068.
private const val PREFIX_CODE = "(?![A-Z]+-$DATE_CODE)[A-Z0-9]{1,16}-[0-9]{2,9}"
private const val COMPACT_CODE = "T28[0-9]{3}|[A-Z]+[0-9]+ [0-9]{2,7}|[A-Z]{2,12} ?[0-9]{3,7}"
private val numbered = Regex(
    "(?<![A-Z0-9])(?:$FC2_CODE|$DATE_CODE|$PREFIX_CODE|$COMPACT_CODE)(?![A-Z0-9])",
    RegexOption.IGNORE_CASE,
)
private val technicalPrefix = Regex("""(?:H|X|BT|AV|HEVC|AVC|AAC|DTS|HDR|DDP|MP|WEB|EP|SEASON|PART|VOL|CD|DISC|DVD|BLURAY)""")
private val episodePrefix = Regex("S[0-9]{1,3}")
private val dateNumber = Regex("[0-9]{6}-[0-9]{3,5}")
internal const val META_QUERY_LIMIT = 240

internal fun metaTubeQuery(input: String): String? = input.replace('\u3000', ' ').trim().takeIf {
    it.length in 1..META_QUERY_LIMIT && it.any(Char::isLetterOrDigit) &&
        it.none(Char::isISOControl) && !it.contains("://") && !it.startsWith("//")
}

private val providerName = Regex("[A-Za-z0-9_-]{1,32}")
private val providerId = Regex("[A-Za-z0-9_-]{1,120}")

private fun normalizedNumberText(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFKC).trim().replace(dash, "-")

private fun canonicalNumber(raw: String): String? {
    val token = raw.uppercase(Locale.ROOT).replace(' ', '-')
    if (dateNumber.matches(token)) return token
    // This series has a numeric prefix. Other unseparated digit runs have no reliable split.
    if (token.startsWith("T28") && token.length == 6 && token.drop(3).all(Char::isDigit)) return "T28-" + token.drop(3)
    if (token.startsWith("FC2")) {
        val tail = token.removePrefix("FC2").trimStart('-')
        val digits = tail.removePrefix("PPV").trimStart('-')
        if (digits.length in 3..9 && digits.all(Char::isDigit))
            return (if (tail.startsWith("PPV")) "FC2-PPV-" else "FC2-") + digits
    }
    val digits = token.takeLastWhile(Char::isDigit)
    val prefix = token.dropLast(digits.length).removeSuffix("-")
    if (prefix.none(Char::isLetter) || technicalPrefix.matches(prefix) || prefix.matches(episodePrefix)) return null
    // Ordinary film names followed by a release year must not become adult catalogue numbers.
    if ('-' !in raw && (digits.toIntOrNull() ?: 0) in 1900..2099) return null
    return "$prefix-$digits"
}

internal fun metaTubeNumber(input: String): String? =
    numbered.matchEntire(normalizedNumberText(input))?.value?.let(::canonicalNumber)

internal fun metaTubeNumberInFilename(filename: String): String? {
    val name = normalizedNumberText(filename)
    val matches = numbered.findAll(name).filter { canonicalNumber(it.value) != null }.toList()
    val first = matches.firstOrNull() ?: return null
    // A numbered title such as FIRST IMPRESSION 177 can follow an explicit catalogue ID.
    // Keep rejecting conflicting explicit IDs, including compilations.
    val bracketed = first.range.first == 1 && when (name.first()) {
        '【' -> name.getOrNull(first.range.last + 1) == '】'
        '[' -> name.getOrNull(first.range.last + 1) == ']'
        else -> false
    }
    return matches.filterNot {
        bracketed && it != first && name.getOrNull(it.range.first - 1) !in listOf('【', '[') &&
            it.value.substringBefore(' ').length >= 5 && ' ' in it.value &&
            it.value.substringBefore(' ').all(Char::isLetter)
    }
        .mapNotNull { canonicalNumber(it.value) }.distinct().singleOrNull()
}

internal fun LibraryWork.metaTubeNumber(): String? = detectedNumber

internal fun sameMetaTubeNumber(first: String, second: String): Boolean =
    first.replace("FC2-PPV-", "FC2-") == second.replace("FC2-PPV-", "FC2-")

private val fileTags = Regex("""(?i)(?:[ ._-]*\[(?:C|U|UC|CU|中字|中文字幕|4K|1080p|720p|HEVC|[HX]26[45])])+\s*$""")

// Preserve the original language and case. Strip the identifier and container, not title punctuation.
internal fun metaTubeTitle(filename: String): String? {
    val stem = filename.replace(mediaExtension, "").replace(fileTags, "")
    val match = numbered.findAll(normalizedNumberText(stem)).firstOrNull { canonicalNumber(it.value) != null }
    val normalized = Normalizer.normalize(stem, Normalizer.Form.NFKC).trim()
    val tail = if (match == null) normalized else normalized.drop(match.range.last + 1)
    return metaTubeQuery(tail.trimStart { it.isWhitespace() || it in "】])）_-·.:" }.take(META_QUERY_LIMIT))
}

internal fun LibraryWork.metaTubeTitleQuery(): String? =
    media.firstNotNullOfOrNull { metaTubeTitle(it.file.name) }

internal class MetaTubeConfigStore(context: Context) {
    private val app = context.applicationContext
    private val settings = context.appearancePreferences()
    private val directory = File(context.noBackupFilesDir, "metatube")
    private val file = AtomicFile(File(directory, "connection"))
    private val alias = "${context.packageName}.metatube.${digestKey(directory.absolutePath)}"
    private val localSettings get() = SourceCatalog.preferences(app)
    private val localSelected get() = localSettings.getBoolean("metadata_on_device", false)
    // Keep disabled sites in the order so toggling one back on restores its priority.
    val sourceOrder get() = SourcePreferences.order(localSettings, SourceCatalog.entries(app))

    fun setSourceOrder(order: List<DeviceSource>) {
        require(order.size == order.distinct().size && order.toSet() == SourceCatalog.entries(app).toSet())
        localSettings.edit().putString(SourcePreferences.ORDER, order.joinToString(",") { it.key }).apply()
    }

    var parallelSites: Boolean
        get() = localSettings.getBoolean(SourcePreferences.PARALLEL, false)
        set(value) { check(localSettings.edit().putBoolean(SourcePreferences.PARALLEL, value).commit()) }

    val nativeMovies get() = localSettings.getStringSet(NativeMetaTube.MOVIES, emptySet()).orEmpty()
    val nativeActors get() = localSettings.getBoolean(NativeMetaTube.ACTORS, false)
    val sources get() = sourceOrder.filterTo(linkedSetOf()) {
        localSettings.getBoolean(it.key, it == DeviceSource.Jav321 && localSelected)
    }.also { selected ->
        val enabled = nativeMovies
        if (enabled.isNotEmpty()) selected.addAll(NativeMetaTube.movies.filter { it.nativeName in enabled })
    }

    // Native permissions are opted into on this device only. Imported rules and sync cannot
    // impersonate them. Keep the local master switch and the JSON selections independent.
    fun setNative(movies: Set<String>, actors: Boolean, expectedOwner: String): Unit = synchronized(lock) {
        require(movies.all(NativeMetaTube.hosts::containsKey))
        val account = (app as com.snaix.pikpak.DroidApplication).accounts
        val prefs = localSettings
        check(account.current.value?.account?.dataScope == expectedOwner)
        val rules = sources.filter { it.nativeName == null }
        val enable = movies.isNotEmpty() && movies != nativeMovies
        val anySelected = rules.isNotEmpty() || movies.isNotEmpty()
        val edit = prefs.edit().putStringSet(NativeMetaTube.MOVIES, movies.toSet())
            .putBoolean(NativeMetaTube.ACTORS, actors)
            .putBoolean(DeviceSource.Jav321.key, DeviceSource.Jav321 in rules)
            .putBoolean(SourcePreferences.DEVICE, anySelected && (localSelected || enable))
        check(settings.edit().putBoolean("metadata_remote_enabled", remote).commit())
        check(edit.commit())
        revision.update { it + 1 }
    }
    val device get() = localSelected && sources.isNotEmpty()
    val hasServer get() = file.baseFile.isFile
    val remote get() = settings.getBoolean("metadata_remote_enabled", hasServer && !localSelected)
    val configured get() = device || (remote && hasServer)

    fun selectDevice(enabled: Boolean): Unit = synchronized(lock) {
        val selected = sources
        check(settings.edit().putBoolean("metadata_remote_enabled", remote).commit())
        check(localSettings.edit().putBoolean(DeviceSource.Jav321.key, DeviceSource.Jav321 in selected || (enabled && selected.isEmpty()))
            .putBoolean("metadata_on_device", enabled).commit())
        revision.update { it + 1 }
    }

    fun setSource(source: DeviceSource, enabled: Boolean): Unit = synchronized(lock) {
        val selected = sources
        if (enabled) selected.add(source) else selected.remove(source)
        check(settings.edit().putBoolean("metadata_remote_enabled", remote).commit())
        val edit = localSettings.edit().putBoolean("metadata_on_device", selected.isNotEmpty())
        SourceCatalog.entries(app).forEach { edit.putBoolean(it.key, it in selected) }
        check(edit.commit())
        revision.update { it + 1 }
    }

    fun setRemote(enabled: Boolean): Unit = synchronized(lock) {
        check(settings.edit().putBoolean("metadata_remote_enabled", enabled).commit())
        revision.update { it + 1 }
    }

    fun selected(): MetaTubeConnection? = synchronized(lock) {
        val saved = read()
        val server = saved?.takeIf { remote }
        if (!device) server else MetaTubeConnection(
            // Keep existing matches and artwork under their original cache identity.
            saved?.endpoint ?: Uri.parse("device://metadata"), server?.token, sources, remote = server != null,
            sites = DeviceSites.read(app), nativeActors = nativeActors, parallelSites = parallelSites)
    }

    val enabled get() = settings.getBoolean(ENABLED, true)
    val active get() = configured && enabled

    fun setEnabled(enabled: Boolean): Unit = synchronized(lock) {
        if (settings.getBoolean(ENABLED, true) != enabled) {
            check(settings.edit().putBoolean(ENABLED, enabled).commit())
            revision.update { it + 1 }
        }
    }

    fun readActive(): MetaTubeConnection? = synchronized(lock) { if (active) selected() else null }

    fun read(): MetaTubeConnection? = synchronized(lock) {
        if (!hasServer) return@synchronized null
        val key = keys().getKey(alias, null) as? SecretKey ?: return@synchronized null
        val encrypted = file.readFully()
        check(encrypted.size in 29..8192)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, 12))
        val decoded = cipher.doFinal(encrypted, 12, encrypted.size - 12)
        try {
            val json = JSONObject(decoded.decodeToString())
            val endpoint = metaTubeEndpoint(json.getString("endpoint")) ?: return@synchronized null
            val token = json.optString("token").takeIf(String::isNotEmpty)
            if (token != null && !validMetaTubeToken(token)) return@synchronized null
            MetaTubeConnection(endpoint, token)
        } finally {
            decoded.fill(0)
        }
    }

    fun save(connection: MetaTubeConnection) = synchronized(lock) {
        require(metaTubeEndpoint(connection.endpoint.toString()) == connection.endpoint)
        require(connection.token == null || validMetaTubeToken(connection.token))
        val key = keys().getKey(alias, null) as? SecretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
            }.generateKey()
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, key) }
        check(cipher.iv.size == 12)
        val plain = JSONObject().put("endpoint", connection.endpoint.toString())
            .put("token", connection.token).toString().encodeToByteArray()
        try {
            val stream = file.startWrite()
            try {
                stream.write(cipher.iv)
                stream.write(cipher.doFinal(plain))
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        } finally {
            plain.fill(0)
        }
        revision.update { it + 1 }
    }

    fun clear() = synchronized(lock) {
        file.delete()
        check(!hasServer)
        revision.update { it + 1 }
        keys().deleteEntry(alias)
    }

    private fun keys() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    companion object {
        val revision = MutableStateFlow(0)
        private val lock = Any()
        fun invalidateMetadata() = revision.update { it + 1 }
        private const val ENABLED = "metadata_metatube_enabled"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val CIPHER = "AES/GCM/NoPadding"
    }
}

internal data class MetaTubeCandidate(val provider: String, val id: String, val number: String, val title: String, val deviceCover: String? = null, val local: Boolean = false) {
    companion object {
        fun from(json: JSONObject): MetaTubeCandidate? {
            val provider = json.optString("provider").takeIf(providerName::matches) ?: return null
            val id = json.optString("id").takeIf(providerId::matches) ?: return null
            val raw = (json.opt("number") as? String)?.trim()?.takeIf {
                it.length in 1..80 && it.none(Char::isISOControl)
            } ?: return null
            val number = metaTubeNumber(raw) ?: raw
            val title = json.optString("title").trim().take(240).takeIf(String::isNotEmpty) ?: return null
            return MetaTubeCandidate(provider, id, number, title, json.optString("deviceCover").takeIf { it.length in 1..2048 },
                json.optBoolean("local", json.has("deviceCover")))
        }
    }
}

internal data class MetaTubeMatch(
    val movie: MetaTubeCandidate,
    override val summary: String,
    override val release: String,
    override val duration: Int?,
    override val studio: String,
    override val cast: List<String>,
    override val genres: List<String>,
    val automatic: Boolean = false,
    val needsDetails: Boolean = false,
    val portraits: Map<String, String>? = null,
    val stills: List<String> = emptyList(),
    val director: String = "",
    val series: String = "",
) : AdultLibraryMetadata {
    override val number get() = movie.number
    override val title get() = movie.title

    fun json() = JSONObject().put("provider", movie.provider).put("id", movie.id)
        .put("number", movie.number).put("title", movie.title).put("deviceCover", movie.deviceCover).put("local", movie.local).put("summary", summary)
        .put("release_date", release).put("runtime", duration).put("maker", studio)
        .put("actors", JSONArray(cast)).put("genres", JSONArray(genres)).put("automatic", automatic)
        .apply { if (needsDetails) put("needsDetails", true) }
        .apply { portraits?.let { put("portraits", JSONObject(it)) } }
        .apply {
            if (stills.isNotEmpty()) put("preview_images", JSONArray(stills.take(24)))
            if (director.isNotBlank()) put("director", director)
            if (series.isNotBlank()) put("series", series)
        }

    companion object {
        fun from(json: JSONObject): MetaTubeMatch? {
            val movie = MetaTubeCandidate.from(json) ?: return null
            fun names(key: String) = json.optJSONArray(key)?.let { values ->
                (0 until minOf(values.length(), 24)).mapNotNull { idx ->
                    (values.opt(idx) as? String)?.trim()?.take(120)?.takeIf(String::isNotBlank)
                }.distinct()
            }.orEmpty()
            return MetaTubeMatch(movie, json.optString("summary").trim().take(4000),
                json.optString("release_date").take(10).takeIf {
                    it != "0001-01-01" && it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                }.orEmpty(),
                json.optInt("runtime").takeIf { it in 1..1800 }, json.optString("maker").trim().take(120),
                names("actors"), names("genres"), json.optBoolean("automatic"), json.optBoolean("needsDetails"),
                json.optJSONObject("portraits")?.let { photos ->
                    names("actors").filter(photos::has).associateWith { photos.optString(it) }
                }, json.optJSONArray("preview_images")?.let { images ->
                    (0 until minOf(images.length(), 24)).mapNotNull { idx ->
                        (images.opt(idx) as? String)?.takeIf { it.length in 1..2048 && it.none(Char::isISOControl) }
                    }.distinct()
                }.orEmpty(), (json.opt("director") as? String)?.trim()?.take(120).orEmpty(),
                (json.opt("series") as? String)?.trim()?.take(120).orEmpty())
        }
    }
}

internal class MetaTubeFailure(val status: Int, val site: Boolean = false, val verification: Boolean = false, val region: Boolean = false, val challenge: DeviceSource? = null, val retryAfterSeconds: Long? = null) : Exception("MetaTube HTTP $status")

internal suspend fun MetaTubeConfigStore.lookupMetaTubeMatch(
    clients: Map<DeviceSource?, MetaTubeClient>, requests: LibraryMetadataRequests,
    number: String, title: String?, current: () -> Boolean,
): LibraryLookup<MetaTubeMatch> {
    val sites = buildList<DeviceSource?> {
        addAll(sourceOrder.filter { it in clients })
        addAll(clients.keys.filterNotNull().filter { it.nativeName != null })
        if (null in clients) add(null)
    }
    return requests.firstMatch(LibraryMetadataProvider.MetaTube, sites, parallelSites) { site ->
        val client = clients.getValue(site)
        exactMetaTubeMatch(client, number, number, current)
            ?: title?.takeIf { current() && site?.nativeName == null && site?.compiledRule?.search?.mode != "detail" && it.length >= 4 && it != number }
                ?.let { exactMetaTubeMatch(client, it, number, current) }
    }
}

private suspend fun exactMetaTubeMatch(
    client: MetaTubeClient, query: String, number: String, current: () -> Boolean,
): MetaTubeMatch? {
    var transient: Exception? = null
    val candidates = client.search(query, exactNumber = number)
    for (candidate in candidates) {
        if (!current()) return null
        try {
            val match = client.details(candidate)
            if (sameMetaTubeNumber(match.movie.number, number)) return match
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: MetaTubeFailure) {
            if (error.status >= 500) transient = error
            else if (error.status != 404) throw error
        } catch (error: java.io.IOException) {
            transient = error
        } catch (error: IllegalArgumentException) {
            transient = error
        } catch (error: org.json.JSONException) {
            transient = error
        } catch (error: IllegalStateException) {
            transient = error
        }
    }
    transient?.let { throw it } // Do not cache a transport failure as a missing movie.
    return null
}

internal fun validRemoteStill(provider: String, url: String): Boolean {
    val source = NativeMetaTube.movies.firstOrNull { it.nativeName == provider } ?: return false
    return NativeMetaTube.artwork(source, url) != null
}

// The SDK also caps native calls process-wide. Limit workers before entering JNI so a
// cancelled search never leaves dozens of IO threads waiting for a native permit.
private val interactiveNativeIo = Dispatchers.IO.limitedParallelism(3)

internal class MetaTubeClient(private val connection: MetaTubeConnection) {
    private val local = connection.sources.takeIf { it.isNotEmpty() }?.let { DeviceMovieSources(it, connection.sites, connection.nativeActors) }

    suspend fun serverProviders(): Set<String>? {
        val version = json(listOf("v1", "db", "version")).getJSONObject("data").optString("version")
        check(version.isNotBlank())
        return try {
            json(listOf("v1", "providers")).getJSONObject("data").getJSONObject("movie_providers").keys().asSequence().toSet()
        } catch (error: MetaTubeFailure) {
            if (error.status == 404 || error.status == 405) null else throw error
        }
    }

    suspend fun search(query: String, exactNumber: String? = null): List<MetaTubeCandidate> {
        val input = requireNotNull(metaTubeQuery(query))
        val number = metaTubeNumber(input)
        val terms = if (number != null && dateNumber.matches(number))
            listOf(number.replace('-', '_'), number) else listOfNotNull(number, input).distinct()
        for (term in terms) {
            val candidates = candidates(term, exactNumber)
            if (candidates.isNotEmpty()) return candidates.sortedByDescending {
                number != null && sameMetaTubeNumber(it.number, number)
            }.take(30)
        }
        return emptyList()
    }

    private suspend fun candidates(term: String, exact: String?): List<MetaTubeCandidate> {
        val found = mutableListOf<MetaTubeCandidate>()
        var failure: Exception? = null
        suspend fun collect(search: suspend () -> List<MetaTubeCandidate>) {
            try {
                found += search().filter { exact == null || sameMetaTubeNumber(it.number, exact) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = error
            }
        }
        local?.let { client ->
            val parallel = exact == null && connection.parallelSites && connection.sources.count { it.nativeName != null } > 1
            collect { runInterruptible(Dispatchers.IO) {
                // JSON rules can depend on earlier results. Keep their ordering and conditions.
                client.search(term, manual = exact == null, includeNative = !parallel)
            } }
            if (parallel) {
                val replies = coroutineScope {
                    connection.sources.filter { it.nativeName != null }.map { source ->
                        async {
                            try {
                                Result.success(runInterruptible(interactiveNativeIo) { NativeMetaTube.search(source, term) })
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        }
                    }.awaitAll()
                }
                // awaitAll preserves selection order even if the last source returns first.
                replies.forEach { reply -> collect { reply.getOrThrow() } }
            }
        }
        if (connection.remote && (exact == null || found.isEmpty())) collect { remoteCandidates(term) }
        if (found.isEmpty()) failure?.let { throw it }
        return found.distinctBy { it.provider.lowercase(Locale.ROOT) to it.id }
    }

    internal suspend fun remoteCandidates(term: String, provider: String? = null): List<MetaTubeCandidate> {
        return try {
            val query = mutableMapOf("q" to term)
            if (provider != null) {
                query["provider"] = provider
                query["fallback"] = "false"
            }
            val response = json(listOf("v1", "movies", "search"), query)
            if (response.has("data") && response.isNull("data")) return emptyList()
            val results = response.getJSONArray("data")
            (0 until minOf(results.length(), 80)).mapNotNull { results.optJSONObject(it)?.let(MetaTubeCandidate::from)?.copy(local = false, deviceCover = null) }
        } catch (error: MetaTubeFailure) {
            if (error.status == 404) emptyList() else throw error
        }
    }

    suspend fun details(movie: MetaTubeCandidate): MetaTubeMatch {
        val result = if (movie.local || !connection.remote) {
            runInterruptible(Dispatchers.IO) { checkNotNull(local).details(movie) }
        } else MetaTubeMatch.from(json(listOf("v1", "movies", movie.provider, movie.id)).getJSONObject("data"))
            ?: error("Invalid MetaTube film metadata")
        check(result.movie.provider.equals(movie.provider, ignoreCase = true) && result.movie.id == movie.id &&
            sameMetaTubeNumber(result.movie.number, movie.number))
        return if (movie.local || !connection.remote) result.copy(automatic = false)
        else result.copy(movie = result.movie.copy(local = false, deviceCover = null), automatic = false,
            stills = result.stills.filter { validRemoteStill(movie.provider, it) })
    }

    fun portrait(match: MetaTubeMatch, name: String): ByteArray? {
        if (match.movie.local) return local?.portrait(match, name)
        if (!connection.remote) return null
        val bytes = request(listOf("v1", "actors", "search"), mapOf("q" to name), 512 * 1024, "application/json")
        val results = JSONObject(bytes.decodeToString()).optJSONArray("data") ?: return null
        val actor = (0 until results.length()).mapNotNull(results::optJSONObject)
            .singleOrNull { it.optString("name").trim().equals(name, true) } ?: return null
        val provider = actor.getString("provider")
        val id = actor.getString("id")
        if (listOf(provider, id).any { it.isBlank() || it == "." || it == ".." }) return null
        return request(listOf("v1", "images", "primary", provider, id), null, 3 * 1024 * 1024, "image/*")
    }

    fun stillBytes(movie: MetaTubeCandidate, url: String): ByteArray {
        if (movie.local) return checkNotNull(local).still(movie, url)
        check(connection.remote)
        require(validRemoteStill(movie.provider, url))
        return request(listOf("v1", "images", "backdrop", movie.provider, movie.id),
            mapOf("url" to url), 3 * 1024 * 1024, "image/*")
    }

    fun coverBytes(movie: MetaTubeCandidate): ByteArray =
        if (movie.local || !connection.remote) checkNotNull(local).cover(movie) else request(listOf("v1", "images", "primary", movie.provider, movie.id), null, 3 * 1024 * 1024, "image/*")

    private suspend fun json(path: List<String>, query: Map<String, String>? = null): JSONObject =
        runInterruptible(Dispatchers.IO) { JSONObject(request(path, query, 512 * 1024, "application/json").decodeToString()) }

    private fun request(path: List<String>, query: Map<String, String>?, maxSize: Int, accept: String): ByteArray {
        check(connection.remote)
        val address = connection.endpoint.buildUpon().apply {
            path.forEach(::appendPath)
            query?.forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build()
        val http = URL(address.toString()).openConnection() as HttpURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.connectTimeout = 6000
            http.readTimeout = 10000
            http.setRequestProperty("Accept", accept)
            connection.token?.takeIf(String::isNotEmpty)?.let { http.setRequestProperty("Authorization", "Bearer $it") }
            val status = http.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                // Only recognize this structured server error. Never display raw response bodies.
                val region = status in 400..599 && runCatching {
                    val body = http.errorStream?.readBounded(4096)?.decodeToString() ?: return@runCatching false
                    JSONObject(body).optJSONObject("error")?.optString("message") == "not-available-in-your-region"
                }.getOrDefault(false)
                throw MetaTubeFailure(status, region = region, retryAfterSeconds = retryAfter(http.getHeaderField("Retry-After")))
            }
            return http.readBounded(maxSize)
        } finally {
            http.disconnect()
        }
    }
}

internal class MetaTubeMatchStore(context: Context) {
    private val records = ProviderRecords(context,"metatube")

    fun read(owner: String, files: List<String>, endpoint: Uri): MetaTubeMatch? = synchronized(lock) {
        val server = digestKey(endpoint.toString())
        files.firstNotNullOfOrNull { id -> records.get(owner,id)?.let { readMatch(it,server) } }
    }

    fun library(owner: String, fileIds: Sequence<String>, endpoint: Uri): Map<String, MetaTubeMatch> = synchronized(lock) {
        val server = digestKey(endpoint.toString())
        records.read(owner, fileIds) { readMatch(it, server) }
    }

    fun nsfwBindings(owner: String, fileIds: Sequence<String>): Map<String, LibraryNsfwBinding> = synchronized(lock) {
        records.read(owner, fileIds, ::readNsfwBinding)
    }

    fun nsfwBinding(owner: String, fileId: String): LibraryNsfwBinding? = synchronized(lock) {
        records.get(owner,fileId)?.let(::readNsfwBinding)
    }

    // Legacy rows use a URL-safe SHA-256 of the cloud file ID. It is identical on every device.
    fun personalSection(owner: String) = libraryRecordSection("metatube-matches", lock, { records.rows(owner) },
        "match", validate = { key, value ->
            require(hashedFileId.matches(key))
            val selection = portableSelection(value, stored = false)
            require(selection != null && sameRecord(selection, value))
        }, project = ::personalChoice, write = { id, value ->
            if (value == null) remove("match", id)
            else {
                val previous = get("match", id)
                // An automatic match for the same item can supply the existing device's details.
                val cached = previous?.takeIf { !value.optBoolean("skipAutomatic") &&
                    sameRecord(portableSelection(it, stored = true), value) }
                val next = cached?.put("automatic", false) ?: choiceRecord(value)
                put("match", id, next.put("decision", value))
            }
        })

    private fun portableSelection(record: JSONObject, stored: Boolean): JSONObject? {
        if (record.optBoolean("skipAutomatic")) return JSONObject().put("skipAutomatic", true)
        val provider = (record.opt("provider") as? String)?.takeIf(providerName::matches) ?: return null
        val id = (record.opt("id") as? String)?.takeIf(providerId::matches) ?: return null
        val number = (record.opt("number") as? String)?.takeIf(catalogueNumber::matches) ?: return null
        val local = record.optBoolean("local", stored && record.has("deviceCover"))
        return JSONObject().put("provider", provider).put("id", id).put("number", number).put("local", local)
    }

    private fun personalChoice(record: JSONObject): JSONObject? {
        if (record.optBoolean("automatic")) return null
        return portableSelection(record.optJSONObject("decision") ?: record, stored = true)
    }

    // Only the active device's provider can supply descriptions and image URLs.
    private fun choiceRecord(choice: JSONObject) = JSONObject(choice.toString()).apply {
        put("server", PORTABLE)
        if (!optBoolean("skipAutomatic")) put("title", getString("number")).put("needsDetails", true)
    }

    private fun readNsfwBinding(record: JSONObject): LibraryNsfwBinding? {
        if (record.optString("server").isBlank() || record.optBoolean("skipAutomatic")) return null
        return MetaTubeCandidate.from(record)?.let { LibraryNsfwBinding(it.number, record.optBoolean("automatic")) }
    }

    private fun readMatch(record: JSONObject, server: String): MetaTubeMatch? {
        if (record.optString("server") == server) return MetaTubeMatch.from(record)
        return personalChoice(record)?.let(::choiceRecord)?.let(MetaTubeMatch::from)
    }

    fun bind(owner: String, fileId: String, endpoint: Uri, value: MetaTubeMatch,
        epoch: Int = MetaTubeConfigStore.revision.value,
    ): Boolean = synchronized(lock) {
        if (epoch != MetaTubeConfigStore.revision.value) return@synchronized false
        val record = value.json().put("server", digestKey(endpoint.toString()))
        val previous = records.get(owner, fileId)?.let(::personalChoice)
        records.put(owner, fileId, record)
        if (!sameRecord(previous, personalChoice(record))) PersonalChanges.notify(owner, "media-library/metatube-matches")
        true
    }

    fun allowsAutomatic(owner: String, files: List<String>, endpoint: Uri, number: String): Boolean = synchronized(lock) {
        val server = digestKey(endpoint.toString())
        files.none { id ->
            records.get(owner, id)?.let { row ->
                personalChoice(row) != null || row.optString("server") == server && (
                    row.optBoolean("skipAutomatic") || MetaTubeMatch.from(row)?.let {
                        !it.automatic || sameMetaTubeNumber(it.movie.number, number)
                    } == true)
            } == true
        }
    }

    fun bindAutomatic(owner: String, files: List<String>, endpoint: Uri, match: MetaTubeMatch,
        epoch: Int = MetaTubeConfigStore.revision.value,
    ): Boolean = synchronized(lock) {
        if (files.isEmpty() || !allowsAutomatic(owner, files, endpoint, match.movie.number)) return@synchronized false
        bind(owner, files.first(), endpoint, match.copy(automatic = true), epoch)
    }

    fun unbind(owner: String, files: List<String>, endpoint: Uri, epoch: Int = MetaTubeConfigStore.revision.value): Boolean = synchronized(lock) {
        if (epoch != MetaTubeConfigStore.revision.value) return@synchronized false
        val server = digestKey(endpoint.toString())
        var changed = false
        records.rows(owner).edit {
            for (file in files) {
                val key = digestKey(file)
                if (get("match", key)?.optBoolean("skipAutomatic") != true) changed = true
                put("match", key, JSONObject().put("server", server).put("skipAutomatic", true))
            }
        }
        if (changed) PersonalChanges.notify(owner, "media-library/metatube-matches")
        true
    }

    fun clearCache(owner: String) = synchronized(lock) {
        try {
            records.rows(owner).edit {
                for ((id,body) in texts("match")) {
                    val json = JSONObject(body)
                    if (json.optBoolean("skipAutomatic") || MetaTubeCandidate.from(json) == null) continue
                    for (key in listOf("summary", "release_date", "runtime", "maker", "actors", "genres")) json.remove(key)
                    put("match",id,json.put("needsDetails",true))
                }
            }
        } finally {
            AdultArtwork.clear()
            MetaTubeConfigStore.invalidateMetadata()
        }
    }

    fun refresh(owner: String, files: List<String>, endpoint: Uri, existing: MetaTubeMatch,
        refreshed: MetaTubeMatch, epoch: Int,
    ): Boolean = synchronized(lock) {
        if (epoch != MetaTubeConfigStore.revision.value || !existing.needsDetails ||
            !refreshed.movie.provider.equals(existing.movie.provider, ignoreCase = true) ||
            refreshed.movie.id != existing.movie.id || !sameMetaTubeNumber(refreshed.movie.number, existing.movie.number)
        ) return@synchronized false
        val server = digestKey(endpoint.toString())
        val bound = files.filter { records.get(owner,it)?.let { row -> readMatch(row,server) } == existing }
        bound.forEach { id ->
            val decision = records.get(owner, id)?.let(::personalChoice)
            val row = refreshed.copy(automatic = existing.automatic, needsDetails = false).json()
                .put("server", server).put("decision", decision)
            records.put(owner, id, row)
        }
        bound.isNotEmpty()
    }

    fun forget(owner: String) = synchronized(lock) {
        records.forget(owner)
    }

    private companion object {
        val lock = Any()
        const val PORTABLE = "personal"
        val hashedFileId = Regex("[A-Za-z0-9_-]{43}")
        val catalogueNumber = Regex("""[\p{L}\p{N}._+() -]{1,80}""")
    }
}

internal fun HttpURLConnection.readBounded(maxSize: Int): ByteArray {
    check(contentLength <= maxSize)
    return inputStream.readBounded(maxSize)
}

private fun java.io.InputStream.readBounded(maxSize: Int): ByteArray {
    val output = ByteArrayOutputStream()
    use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val size = input.read(buffer)
            if (size == -1) break
            check(output.size() <= maxSize - size)
            output.write(buffer, 0, size)
        }
    }
    return output.toByteArray()
}
