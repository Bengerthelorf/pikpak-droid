package com.snaix.pikpak.player.danmaku

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Xml
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.parseScreenTitle
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

internal data class DanmakuComment(val timeMs: Long, val mode: Int, val color: Int, val text: String)

internal fun danmakuComment(params: String, message: String, xml: Boolean): DanmakuComment? {
    val fields = params.split(',', limit = 5)
    val seconds = fields.getOrNull(0)?.toDoubleOrNull() ?: return null
    val mode = fields.getOrNull(1)?.toIntOrNull() ?: return null
    val color = fields.getOrNull(if (xml) 3 else 2)?.toIntOrNull() ?: 0xffffff
    val text = message.take(200).replace('\n', ' ').trim()
    if (seconds !in 0.0..2_147_483_647.0 || (mode != 1 && mode != 4 && mode != 5) || text.isEmpty()) return null
    return DanmakuComment((seconds * 1000).toLong(), mode, color or 0xff000000.toInt(), text)
}

private const val MAX_BYTES = 8 * 1024 * 1024
private const val MAX_COMMENTS = 50_000

private fun InputStream.boundedBytes(): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        require(output.size() + count <= MAX_BYTES)
        output.write(buffer, 0, count)
    }
}

internal fun readDanmakuXml(input: InputStream): List<DanmakuComment> {
    val parser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    parser.setInput(input.boundedBytes().inputStream(), null)
    val comments = ArrayList<DanmakuComment>()
    while (parser.nextToken() != XmlPullParser.END_DOCUMENT) {
        require(parser.eventType != XmlPullParser.DOCDECL)
        if (parser.eventType != XmlPullParser.START_TAG || parser.name != "d") continue
        val params = parser.getAttributeValue(null, "p").orEmpty()
        danmakuComment(params, parser.nextText(), xml = true)?.let(comments::add)
        require(comments.size <= MAX_COMMENTS)
    }
    return comments.sortedBy { it.timeMs }
}

/** The suggested title remains editable, and the user confirms the exact season and episode. */
internal data class DanmakuQuery(val title: String, val episode: String = "")

internal fun danmakuSearchQuery(fileName: String): DanmakuQuery {
    val parsed = parseScreenTitle(fileName)
    val episode = parsed.part?.takeUnless { it.kind == ScreenKind.Collection }?.episode
    return DanmakuQuery(parsed.title, episode?.toString().orEmpty())
}

internal data class DanmakuEpisode(
    val id: Long, val label: String, val animeId: Long = 0, val seriesTitle: String = "", val episodeTitle: String = "", val type: String = "",
)
internal data class DanmakuMatches(val episodes: List<DanmakuEpisode>, val hasMore: Boolean)

internal fun readDanmakuMatches(body: JSONObject): DanmakuMatches {
    val episodes = body.optJSONArray("animes").objects().flatMap { anime ->
        val title = anime.optString("animeTitle")
        anime.optJSONArray("episodes").objects().mapNotNull { episode ->
            val id = episode.optLong("episodeId")
            if (id <= 0 || title.isBlank()) null
            else {
                val episodeTitle = episode.optString("episodeTitle")
                DanmakuEpisode(id, listOf(title, episodeTitle).filter(String::isNotBlank).joinToString(" · "),
                    anime.optLong("animeId"), title, episodeTitle, anime.optString("type"))
            }
        }
    }
    return DanmakuMatches(episodes, body.optBoolean("hasMore"))
}

internal fun readDanmakuComments(body: JSONObject): List<DanmakuComment> {
    val entries = body.getJSONArray("comments")
    require(entries.length() <= MAX_COMMENTS)
    return (0 until entries.length()).mapNotNull { index ->
        val entry = entries.optJSONObject(index) ?: return@mapNotNull null
        danmakuComment(entry.optString("p"), entry.optString("m"), xml = false)
    }.sortedBy { it.timeMs }
}

internal class DanmakuServiceError(val status: Int) : Exception("Danmaku HTTP $status")

internal class DanDanPlay(
    private val cache: DanmakuCache,
    private val appId: String,
    private val secret: String,
    private val origin: URL = URL("https://api.dandanplay.net"),
    private val custom: Boolean = false,
) {
    val configured get() = custom || (appId.isNotBlank() && secret.isNotBlank())
    val serviceId = if (custom) digestKey("danmaku-service", origin.toExternalForm()) else OFFICIAL
    val host: String get() = origin.host

    companion object {
        const val OFFICIAL = "dandanplay"

        fun official(context: Context, cache: DanmakuCache): DanDanPlay {
            val bundled = DanDanPlay(cache, context.getString(R.string.danmaku_app_id),
                context.getString(R.string.danmaku_app_secret))
            if (bundled.configured) return bundled
            // Keep older development installs working when a source build omits credentials.
            val file = File(context.noBackupFilesDir, "dandanplay.json")
            if (file.isFile) {
                val pair = runCatching {
                    val data = JSONObject(file.readText())
                    DanDanPlay(cache, data.getString("appId").trim(), data.getString("appSecret").trim())
                }.getOrNull()
                if (pair != null && pair.configured) return pair
            }
            return bundled
        }

        /** Accept a service root or its full API v2 prefix, including the user's token in the path. */
        fun compatible(address: String, cache: DanmakuCache): DanDanPlay {
            val uri = URI(address.trim())
            require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank())
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            require(uri.port == -1 || uri.port in 1..65535)
            val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
            val prefix = uri.rawPath.orEmpty().trimEnd('/').removeSuffix("/api/v2").trimEnd('/')
            val root = URL("https://${uri.host.lowercase()}$port$prefix")
            return DanDanPlay(cache, "", "", root, custom = true)
        }
    }

    fun search(title: String, episode: String = ""): DanmakuMatches {
        val query = Uri.Builder().appendQueryParameter("anime", title).appendQueryParameter("v2", "true").apply {
            if (episode.isNotEmpty()) appendQueryParameter("episode", episode)
        }.build().encodedQuery!!
        return request("/api/v2/search/episodes", query, ::readDanmakuMatches)
    }

    fun series(id: Long): JSONObject = request("/api/v2/bangumi/$id", "") { it.getJSONObject("bangumi") }

    fun comments(episodeId: Long, cacheOnly: Boolean = false): List<DanmakuComment> {
        require(episodeId > 0)
        val path = "/api/v2/comment/$episodeId"
        val query = "withRelated=true"
        return if (cacheOnly) cache.cached(cacheService(), path, query, ::readDanmakuComments).orEmpty()
        else request(path, query, ::readDanmakuComments)
    }

    private fun cacheService() = digestKey(origin.toExternalForm(), appId)

    private fun <T> request(path: String, query: String, parse: (JSONObject) -> T): T {
        check(configured)
        return cache.load(cacheService(), path, query, { fetch(path, query) }, parse)
    }

    private fun fetch(path: String, query: String): JSONObject {
        var url = URL(origin.toExternalForm().trimEnd('/') + path + if (query.isEmpty()) "" else "?$query")
        repeat(4) { hop ->
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Accept", "application/json")
                if (hop == 0 && !custom) {
                    val timestamp = (System.currentTimeMillis() / 1000).toString()
                    val digest = MessageDigest.getInstance("SHA-256").digest("$appId$timestamp$path$secret".toByteArray())
                    connection.setRequestProperty("X-AppId", appId)
                    connection.setRequestProperty("X-Timestamp", timestamp)
                    connection.setRequestProperty("X-Signature", Base64.encodeToString(digest, Base64.NO_WRAP))
                }
                when (connection.responseCode) {
                    in 200..299 -> {
                        val data = JSONObject(connection.inputStream.use { it.boundedBytes().toString(Charsets.UTF_8) })
                        check(data.optBoolean("success", true))
                        return data
                    }
                    301, 302, 303, 307, 308 -> {
                        url = URL(url, requireNotNull(connection.getHeaderField("Location")))
                        require(url.protocol == "https" && url.userInfo == null)
                    }
                    else -> throw DanmakuServiceError(connection.responseCode)
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Redirect limit")
    }
}
