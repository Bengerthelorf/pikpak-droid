package com.snaix.pikpak.library.theporndb

import android.net.Uri
import android.os.SystemClock
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.library.AdultLibraryMetadata
import com.snaix.pikpak.library.metatube.metaTubeNumber
import com.snaix.pikpak.library.metatube.sameMetaTubeNumber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.Normalizer
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private const val THE_PORN_DB_API = "https://api.theporndb.net"
private const val THE_PORN_DB_API_HOST = "api.theporndb.net"
private const val THE_PORN_DB_PAGE_SIZE = 25
private const val THE_PORN_DB_RESPONSE_LIMIT = 1024 * 1024
private val thePornDbId = Regex("[A-Za-z0-9_-]{1,120}")
private val thePornDbPosterHosts = setOf("cdn.theporndb.net", "thumb.theporndb.net")

internal fun thePornDbPosterUrl(value: String?): String? {
    val raw = value?.trim()?.takeIf { it.length in 1..2048 } ?: return null
    val url = runCatching { URI(raw) }.getOrNull() ?: return null
    val host = url.host?.lowercase(Locale.ROOT) ?: return null
    if (!"https".equals(url.scheme, ignoreCase = true) || host !in thePornDbPosterHosts ||
        url.rawUserInfo != null || url.rawFragment != null || url.port != -1 ||
        url.rawPath.isNullOrBlank() || url.rawPath == "/") return null
    return url.toASCIIString()
}

internal data class ThePornDbMatch(
    val id: String,
    override val number: String,
    override val title: String,
    override val summary: String,
    override val release: String,
    override val duration: Int?,
    override val studio: String,
    override val cast: List<String>,
    override val genres: List<String>,
    val posterUrl: String?,
    val stills: List<String> = emptyList(),
) : AdultLibraryMetadata {
    fun json() = JSONObject().put("id", id).put("number", number).put("title", title)
        .put("summary", summary).put("release", release).put("duration", duration).put("studio", studio)
        .put("cast", JSONArray(cast)).put("genres", JSONArray(genres)).put("posterUrl", posterUrl)
        .apply { if (stills.isNotEmpty()) put("stills", JSONArray(stills.take(24))) }

    companion object {
        fun from(json: JSONObject): ThePornDbMatch? {
            val id = json.text("id", 121)?.takeIf(thePornDbId::matches) ?: return null
            val number = json.text("number", 64)?.let(::metaTubeNumber) ?: return null
            val title = json.text("title", 240) ?: return null
            return ThePornDbMatch(id, number, title, json.text("summary", 4000).orEmpty(),
                json.release("release"), json.optInt("duration").takeIf { it in 1..1800 },
                json.text("studio", 120).orEmpty(), names(json.optJSONArray("cast")), names(json.optJSONArray("genres")),
                thePornDbPosterUrl(json.opt("posterUrl") as? String), json.stillImages())
        }
    }
}

internal class ThePornDbFailure(val status: Int, val retryAfterSeconds: Long? = null) :
    IOException("ThePornDB HTTP $status")

private class ThePornDbRequestLimit(
    private val interval: Long,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    private val gate = Mutex()
    private var nextStart = 0L
    private var retryAt = 0L

    suspend fun <T> read(action: suspend () -> T): T = gate.withLock {
        val now = elapsed()
        if (now < retryAt) throw ThePornDbFailure(429, (retryAt - now - 1L) / 1000L + 1L)
        val wait = nextStart - now
        if (wait > 0) delay(wait)
        nextStart = elapsed() + interval
        try {
            action()
        } catch (failure: ThePornDbFailure) {
            if (failure.status == 429) {
                val started = elapsed()
                val seconds = (failure.retryAfterSeconds ?: 60L).coerceAtLeast(1L)
                retryAt = started + seconds.coerceAtMost((Long.MAX_VALUE - started) / 1000L) * 1000L
            }
            throw failure
        }
    }
}

private val sharedThePornDbLimit = ThePornDbRequestLimit(interval = 1000L)

internal class ThePornDbClient private constructor(
    private val token: String,
    private val limit: ThePornDbRequestLimit,
    private val open: (URL) -> HttpURLConnection,
) {
    constructor(token: String) : this(token, sharedThePornDbLimit, { it.openConnection() as HttpURLConnection })

    internal constructor(
        token: String,
        elapsed: () -> Long = SystemClock::elapsedRealtime,
        open: (URL) -> HttpURLConnection,
    ) : this(token, ThePornDbRequestLimit(interval = 0L, elapsed = elapsed), open)

    init {
        require(validThePornDbToken(token))
    }

    suspend fun check() {
        val profile = get(Uri.parse("$THE_PORN_DB_API/auth/user"))
        val account = profile.optJSONObject("data") ?: profile
        val id = account.opt("id")
        require(id is Number && id.toLong() > 0 || id is String && id.isNotBlank()) {
            "Invalid ThePornDB account response"
        }
    }

    suspend fun match(number: String): ThePornDbMatch? {
        val requested = metaTubeNumber(number) ?: return null
        val external = exactRows("external_id", requested) ?: return null
        val exact = external.ifEmpty { exactRows("sku", requested) ?: return null }
        val ids = exact.map { row -> row.text("id", 121)?.takeIf(thePornDbId::matches) ?: return null }
        val id = ids.distinct().singleOrNull() ?: return null
        return exact.firstNotNullOfOrNull { it.toMatch(id, requested) }
    }

    private suspend fun exactRows(field: String, requested: String): List<JSONObject>? {
        val request = Uri.parse("$THE_PORN_DB_API/jav").buildUpon()
            .appendQueryParameter(field, requested)
            .appendQueryParameter("per_page", THE_PORN_DB_PAGE_SIZE.toString()).build()
        val result = get(request)
        val rows = result.optJSONArray("data") ?: throw IOException("Invalid ThePornDB search response")
        if (!completePage(rows, result.optJSONObject("meta"))) return null

        val entries = rows.objects()
        if (entries.size != rows.length()) throw IOException("Invalid ThePornDB search response")
        return entries.filter { row -> numberMatches(requested, row.opt(field) as? String) }
    }

    private suspend fun get(uri: Uri): JSONObject = limit.read {
        runInterruptible(Dispatchers.IO) {
            val url = URL(uri.toString())
            require(url.protocol == "https" && url.host == THE_PORN_DB_API_HOST && url.port == -1 && url.userInfo == null)
            val connection = open(url)
            try {
                connection.requestMethod = "GET"
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 6000
                connection.readTimeout = 10000
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "PikPak-Droid")
                val status = connection.responseCode
                if (status != HttpURLConnection.HTTP_OK) {
                    throw ThePornDbFailure(status, retryAfter(connection.getHeaderField("Retry-After")))
                }
                if (connection.contentLengthLong > THE_PORN_DB_RESPONSE_LIMIT) throw tooLarge()
                val output = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > THE_PORN_DB_RESPONSE_LIMIT - output.size()) throw tooLarge()
                        output.write(buffer, 0, count)
                    }
                }
                try {
                    JSONObject(output.toString(Charsets.UTF_8.name()))
                } catch (_: JSONException) {
                    throw IOException("Invalid ThePornDB response")
                }
            } finally {
                connection.disconnect()
            }
        }
    }
}

private fun completePage(rows: JSONArray, meta: JSONObject?): Boolean {
    val count = rows.length()
    if (count > THE_PORN_DB_PAGE_SIZE || meta?.optInt("current_page", 1)?.let { it != 1 } == true) return false
    val last = meta?.optInt("last", meta.optInt("last_page", -1)) ?: -1
    val total = meta?.optInt("total", -1) ?: -1
    if (last > 1 || total > count) return false
    return last == 1 || total == count || count < THE_PORN_DB_PAGE_SIZE
}

private fun numberMatches(requested: String, raw: String?): Boolean {
    val sku = raw?.takeIf { it.length in 1..64 } ?: return false
    val value = Normalizer.normalize(sku, Normalizer.Form.NFKC).trim().uppercase(Locale.ROOT).replace(' ', '-')
    metaTubeNumber(value)?.let { return sameMetaTubeNumber(requested, it) }
    val compact = requested.replace("-", "")
    if (value == compact) return true
    return requested.startsWith("FC2-") && (value == "FC2${requested.substringAfterLast('-')}" ||
        value == "FC2PPV${requested.substringAfterLast('-')}")
}

private fun JSONObject.stillImages(): List<String> {
    val images = optJSONArray("stills") ?: optJSONArray("screenshots") ?: return emptyList()
    return (0 until minOf(images.length(), 24)).mapNotNull { index ->
        when (val value = images.opt(index)) {
            is String -> thePornDbPosterUrl(value)
            is JSONObject -> listOf("large", "url", "medium", "full").firstNotNullOfOrNull {
                thePornDbPosterUrl(value.opt(it) as? String)
            }
            else -> null
        }
    }.distinct()
}

private fun JSONObject.toMatch(id: String, number: String): ThePornDbMatch? {
    val title = text("title", 240) ?: return null
    val duration = (opt("duration") as? Number)?.toDouble()?.takeIf { it in 1.0..108_000.0 }
        ?.let { (it / 60.0).roundToInt().coerceAtLeast(1) }
    val posters = optJSONObject("posters")
    val poster = listOf(posters?.opt("medium"), posters?.opt("large"), opt("poster"), posters?.opt("small"),
        posters?.opt("full"), opt("poster_image"), opt("image")).firstNotNullOfOrNull { thePornDbPosterUrl(it as? String) }
    return ThePornDbMatch(id, number, title, text("description", 4000).orEmpty(), release("date"), duration,
        optJSONObject("site")?.text("name", 120).orEmpty(), names(optJSONArray("performers")), names(optJSONArray("tags")), poster,
        stillImages().filterNot { it == poster })
}

private fun JSONObject.text(key: String, limit: Int): String? =
    (opt(key) as? String)?.trim()?.take(limit)?.takeIf(String::isNotEmpty)

private fun JSONObject.release(key: String): String = text(key, 10)?.takeUnless { it == "0001-01-01" }
    ?.let { date -> runCatching { LocalDate.parse(date).toString() }.getOrNull() }.orEmpty()

private fun names(rows: JSONArray?): List<String> = rows?.let { array ->
    (0 until minOf(array.length(), 24)).mapNotNull { position ->
        when (val value = array.opt(position)) {
            is String -> value.trim().take(120).takeIf(String::isNotBlank)
            is JSONObject -> value.text("name", 120)
            else -> null
        }
    }.distinct()
}.orEmpty()

private fun tooLarge() = IOException("ThePornDB response exceeds the size limit")

internal fun retryAfter(header: String?): Long? {
    val value = header?.trim()?.takeIf(String::isNotEmpty) ?: return null
    value.toLongOrNull()?.takeIf { it >= 0L }?.let { return it }
    val date = runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
        ?: return null
    val remaining = date.toEpochMilli() - System.currentTimeMillis()
    return if (remaining <= 0L) 0L else (remaining - 1L) / 1000L + 1L
}
