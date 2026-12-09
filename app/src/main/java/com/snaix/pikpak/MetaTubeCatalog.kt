package com.snaix.pikpak

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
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

internal data class MetaTubeConnection(val endpoint: Uri, val token: String?) {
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

private const val NUMBER = """(?:FC2(?:-PPV)?-[0-9]{3,8}|[A-Z]{2,12}-[0-9]{2,7})"""
private val standaloneNumber = Regex(NUMBER)
private val embeddedNumber = Regex("(?<![A-Z0-9])$NUMBER(?![A-Z0-9])")
private val providerName = Regex("[A-Za-z0-9_-]{1,32}")
private val providerId = Regex("[A-Za-z0-9_-]{1,120}")

private fun normalizedNumberText(value: String) =
    Normalizer.normalize(value, Normalizer.Form.NFKC).trim().uppercase(Locale.ROOT).replace('_', '-')

internal fun metaTubeNumber(input: String): String? = normalizedNumberText(input).takeIf(standaloneNumber::matches)

internal fun metaTubeNumberInFilename(filename: String): String? =
    embeddedNumber.findAll(normalizedNumberText(filename)).map { it.value }.distinct().singleOrNull()

internal fun LibraryWork.metaTubeNumber() = media.mapNotNull { metaTubeNumberInFilename(it.file.name) }
    .distinct().singleOrNull()

internal fun sameMetaTubeNumber(first: String, second: String): Boolean =
    first.replace("FC2-PPV-", "FC2-") == second.replace("FC2-PPV-", "FC2-")

internal class MetaTubeConfigStore(context: Context) {
    private val settings = context.appearancePreferences()
    private val directory = File(context.noBackupFilesDir, "metatube")
    private val file = AtomicFile(File(directory, "connection"))
    private val alias = "${context.packageName}.metatube.${digestKey(directory.absolutePath)}"
    val configured get() = file.baseFile.isFile
    val active get() = configured && settings.getBoolean(ENABLED, true)

    fun setEnabled(enabled: Boolean): Unit = synchronized(lock) {
        if (settings.getBoolean(ENABLED, true) != enabled) {
            check(settings.edit().putBoolean(ENABLED, enabled).commit())
            revision.value++
        }
    }

    fun readActive(): MetaTubeConnection? = synchronized(lock) { if (active) read() else null }

    fun read(): MetaTubeConnection? = synchronized(lock) {
        if (!configured) return@synchronized null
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
        revision.value++
    }

    fun clear() = synchronized(lock) {
        file.delete()
        check(!configured)
        revision.value++
        keys().deleteEntry(alias)
    }

    private fun keys() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    companion object {
        val revision = MutableStateFlow(0)
        private val lock = Any()
        fun invalidateMetadata() = synchronized(lock) { revision.value++ }
        private const val ENABLED = "metadata_metatube_enabled"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val CIPHER = "AES/GCM/NoPadding"
    }
}

internal data class MetaTubeCandidate(val provider: String, val id: String, val number: String, val title: String) {
    companion object {
        fun from(json: JSONObject): MetaTubeCandidate? {
            val provider = json.optString("provider").takeIf(providerName::matches) ?: return null
            val id = json.optString("id").takeIf(providerId::matches) ?: return null
            val number = metaTubeNumber(json.optString("number")) ?: return null
            val title = json.optString("title").trim().take(240).takeIf(String::isNotEmpty) ?: return null
            return MetaTubeCandidate(provider, id, number, title)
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
) : AdultLibraryMetadata {
    override val number get() = movie.number
    override val title get() = movie.title

    fun json() = JSONObject().put("provider", movie.provider).put("id", movie.id)
        .put("number", movie.number).put("title", movie.title).put("summary", summary)
        .put("release_date", release).put("runtime", duration).put("maker", studio)
        .put("actors", JSONArray(cast)).put("genres", JSONArray(genres)).put("automatic", automatic)
        .apply { if (needsDetails) put("needsDetails", true) }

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
                names("actors"), names("genres"), json.optBoolean("automatic"), json.optBoolean("needsDetails"))
        }
    }
}

internal class MetaTubeFailure(val status: Int) : Exception("MetaTube HTTP $status")

internal class MetaTubeClient(private val connection: MetaTubeConnection) {
    suspend fun check() {
        val version = json(listOf("v1", "db", "version")).getJSONObject("data").optString("version")
        check(version.isNotBlank())
    }

    suspend fun search(number: String): List<MetaTubeCandidate> {
        require(metaTubeNumber(number) == number)
        return try {
            val results = json(listOf("v1", "movies", "search"), "q" to number).getJSONArray("data")
            (0 until minOf(results.length(), 80)).mapNotNull { results.optJSONObject(it)?.let(MetaTubeCandidate::from) }
                .filter { sameMetaTubeNumber(it.number, number) }
                .distinctBy { it.provider.lowercase(Locale.ROOT) to it.id }.take(12)
        } catch (error: MetaTubeFailure) {
            if (error.status == 404) emptyList() else throw error
        }
    }

    suspend fun details(movie: MetaTubeCandidate): MetaTubeMatch {
        val result = MetaTubeMatch.from(json(listOf("v1", "movies", movie.provider, movie.id)).getJSONObject("data"))
            ?: error("Invalid MetaTube film metadata")
        check(result.movie.provider.equals(movie.provider, ignoreCase = true) && result.movie.id == movie.id &&
            sameMetaTubeNumber(result.movie.number, movie.number))
        return result.copy(automatic = false)
    }

    suspend fun cover(movie: MetaTubeCandidate): Bitmap? = runInterruptible(Dispatchers.IO) {
        val bytes = request(listOf("v1", "images", "primary", movie.provider, movie.id), null, 3 * 1024 * 1024, "image/*")
        decodeAdultPoster(bytes)
    }

    private suspend fun json(path: List<String>, query: Pair<String, String>? = null): JSONObject =
        runInterruptible(Dispatchers.IO) { JSONObject(request(path, query, 512 * 1024, "application/json").decodeToString()) }

    private fun request(path: List<String>, query: Pair<String, String>?, maxSize: Int, accept: String): ByteArray {
        val address = connection.endpoint.buildUpon().apply {
            path.forEach(::appendPath)
            query?.let { (key, value) -> appendQueryParameter(key, value) }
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
            if (status != HttpURLConnection.HTTP_OK) throw MetaTubeFailure(status)
            check(http.contentLength <= maxSize)
            val output = ByteArrayOutputStream()
            http.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val size = input.read(buffer)
                    if (size == -1) break
                    check(output.size() <= maxSize - size)
                    output.write(buffer, 0, size)
                }
            }
            return output.toByteArray()
        } finally {
            http.disconnect()
        }
    }
}

internal class MetaTubeMatchStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "metatube/matches")
    private fun account(owner: String) = File(directory, digestKey(owner))
    private fun file(owner: String, fileId: String) = File(account(owner), "${digestKey(fileId)}.json")

    fun read(owner: String, files: List<String>, endpoint: Uri): MetaTubeMatch? = synchronized(lock) {
        val server = digestKey(endpoint.toString())
        files.firstNotNullOfOrNull { id -> readMatch(file(owner, id), server) }
    }

    fun library(owner: String, fileIds: Sequence<String>, endpoint: Uri): Map<String, MetaTubeMatch> = synchronized(lock) {
        val server = digestKey(endpoint.toString())
        libraryRecords(owner, fileIds) { readMatch(it, server) }
    }

    fun nsfwBindings(owner: String, fileIds: Sequence<String>): Map<String, LibraryNsfwBinding> = synchronized(lock) {
        libraryRecords(owner, fileIds, ::readNsfwBinding)
    }

    fun nsfwBinding(owner: String, fileId: String): LibraryNsfwBinding? = synchronized(lock) {
        readNsfwBinding(file(owner, fileId))
    }

    private fun readNsfwBinding(path: File): LibraryNsfwBinding? {
        val record = readRecord(path) ?: return null
        if (record.optString("server").isBlank() || record.optBoolean("skipAutomatic")) return null
        return MetaTubeCandidate.from(record)?.let { LibraryNsfwBinding(it.number, record.optBoolean("automatic")) }
    }

    private fun <T> libraryRecords(owner: String, fileIds: Sequence<String>, read: (File) -> T?): Map<String, T> {
        val stored = account(owner).list()?.toHashSet().orEmpty()
        if (stored.isEmpty()) return emptyMap()
        return buildMap {
            for (id in fileIds) {
                val path = file(owner, id)
                if (path.name !in stored && path.name + ".bak" !in stored) continue
                read(path)?.let { put(id, it) }
            }
        }
    }

    private fun readMatch(path: File, server: String): MetaTubeMatch? = readRecord(path, server)?.let(MetaTubeMatch::from)

    private fun readRecord(path: File, server: String? = null): JSONObject? {
        val json = runCatching { JSONObject(AtomicFile(path).readFully().decodeToString()) }.getOrNull()
        return json?.takeIf { server == null || it.optString("server") == server }
    }

    fun bind(owner: String, fileId: String, endpoint: Uri, value: MetaTubeMatch,
        epoch: Int = MetaTubeConfigStore.revision.value,
    ): Boolean = synchronized(lock) {
        if (epoch != MetaTubeConfigStore.revision.value) return@synchronized false
        writeAtomic(file(owner, fileId), value.json().put("server", digestKey(endpoint.toString())))
        true
    }

    fun allowsAutomatic(owner: String, files: List<String>, endpoint: Uri, number: String): Boolean = synchronized(lock) {
        val server = digestKey(endpoint.toString())
        files.none { id ->
            readRecord(file(owner, id), server)?.let { record ->
                record.optBoolean("skipAutomatic") || MetaTubeMatch.from(record)?.let {
                    !it.automatic || sameMetaTubeNumber(it.movie.number, number)
                } == true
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
        files.forEach { writeAtomic(file(owner, it), JSONObject().put("server", server).put("skipAutomatic", true)) }
        true
    }

    fun clearCache(owner: String) = synchronized(lock) {
        try {
            val folder = account(owner)
            val names = folder.list() ?: if (folder.exists()) error("Unable to read MetaTube cache") else return@synchronized
            for (name in names.mapNotNull {
                it.removeSuffix(".bak").takeIf { base -> base.endsWith(".json") }
            }.distinct()) {
                val path = File(folder, name)
                val json = readRecord(path) ?: continue
                if (json.optBoolean("skipAutomatic") || MetaTubeCandidate.from(json) == null) continue
                for (key in listOf("summary", "release_date", "runtime", "maker", "actors", "genres")) json.remove(key)
                writeAtomic(path, json.put("needsDetails", true))
            }
        } finally {
            MetaTubeArtwork.clear()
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
        val bound = files.filter { readMatch(file(owner, it), server) == existing }
        bound.forEach { id ->
            writeAtomic(file(owner, id), refreshed.copy(automatic = existing.automatic, needsDetails = false).json().put("server", server))
        }
        bound.isNotEmpty()
    }

    fun forget(owner: String) = synchronized(lock) {
        account(owner).deleteRecursively()
    }

    private companion object { val lock = Any() }
}
