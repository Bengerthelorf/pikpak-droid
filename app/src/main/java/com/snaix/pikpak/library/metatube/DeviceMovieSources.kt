package com.snaix.pikpak.library.metatube

import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import com.snaix.pikpak.R
import com.snaix.pikpak.library.metadata.decodeAdultPoster
import com.snaix.pikpak.library.theporndb.retryAfter
import com.snaix.pikpak.settings.DeviceSites
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.settings.clearanceCookie
import com.snaix.pikpak.settings.mobileAgent
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.select.Elements

internal enum class DeviceSource(val key: String, val label: String, val description: Int) {
    Jav321("metadata_device_jav321", "JAV321", R.string.metadata_device_jav321),
    JavBus("metadata_device_javbus", "JavBus", R.string.metadata_device_bus),
    MissAv("metadata_device_missav", "MissAV", R.string.metadata_device_miss),
}

// Background lookups never open a browser.
// Only fetch metadata and artwork. Never forward the server credential.
internal class DeviceMovieSources(
    private val sources: Set<DeviceSource>,
    private val sites: DeviceSites = DeviceSites(),
) {
    private val J321 get() = sites.origin(DeviceSource.Jav321)
    private val BUS get() = sites.origin(DeviceSource.JavBus)
    private val MISS = sites.origin(DeviceSource.MissAv)
    private val jav321Enabled = DeviceSource.Jav321 in sources
    private val javBus = DeviceSource.JavBus in sources
    private val missAv = DeviceSource.MissAv in sources
    private val cache = LruCache<Pair<String, String>, MetaTubeMatch>(32)

    fun search(term: String, manual: Boolean): List<MetaTubeCandidate> {
        val found = mutableListOf<MetaTubeCandidate>()
        var failure: Exception? = null
        fun query(block: () -> List<MetaTubeCandidate>) {
            try {
                found += block()
            } catch (error: Exception) {
                if (error !is MetaTubeFailure || error.status != 404) failure = error
            }
        }
        if (javBus) query {
            val doc = page("$BUS/ja/search/${Uri.encode(term)}")
            doc.select("a.movie-box").mapNotNull { card ->
                val id = Uri.parse(card.absUrl("href")).lastPathSegment ?: return@mapNotNull null
                candidate("JavBus", id, card.selectFirst("date")?.text(), card.selectFirst("img")?.attr("title"))
            }
        }
        val number = metaTubeNumber(term)
        if (jav321Enabled && (number != null || found.isEmpty())) query {
            val sku = number?.let(::jav321Sku)
            val id = lookup321(term) ?: sku?.let(::lookup321)
            if (id == null) emptyList() else listOf(details("JAV321", id).movie.withRequestedNumber(number))
        }
        if (missAv && number != null && (manual || found.none { sameMetaTubeNumber(it.number, number) })) query {
            listOf(details("MissAV", number.lowercase()).movie)
        }
        if (found.isEmpty()) failure?.let { throw it }
        return found.distinctBy { it.provider to it.id }
    }

    private fun lookup321(term: String): String? {
        val location = http("$J321/search", term) { response ->
            if (response.responseCode == 200) null else response.getHeaderField("Location")
        } ?: return null
        val path = Uri.parse(location).path ?: return null
        return path.removePrefix("/video/").takeIf { path.startsWith("/video/") && safeId.matches(it) }
    }

    fun details(movie: MetaTubeCandidate): MetaTubeMatch {
        val result = details(movie.provider, movie.id)
        return result.copy(movie = result.movie.withRequestedNumber(movie.number))
    }

    // Only accept padding when the returned catalogue number reproduces this exact SKU.
    private fun MetaTubeCandidate.withRequestedNumber(requested: String?): MetaTubeCandidate {
        if (provider != "JAV321" || requested == null) return this
        val sku = jav321Sku(requested) ?: return this
        return if (number.replace("-", "").equals(sku, true)) copy(number = requested) else this
    }

    private fun details(provider: String, id: String): MetaTubeMatch {
        require(safeId.matches(id))
        val key = provider to id
        cache.get(key)?.let { return it }
        val site = sources.firstOrNull { it.label == provider } ?: throw IOException("Source unavailable on device")
        val match = when (site) {
            DeviceSource.Jav321 -> jav321(id, page("$J321/video/$id"))
            DeviceSource.JavBus -> bus(id, page("$BUS/ja/$id"))
            DeviceSource.MissAv -> miss(id, page("${sites.missIndex}/$id"))
        }
        sites.lookupSucceeded(site)
        cache.put(key, match)
        return match
    }

    fun cover(movie: MetaTubeCandidate): ByteArray {
        val url = movie.deviceCover?.takeUnless { movie.provider == "JavBus" && URL(it).host != URL(BUS).host } ?: details(movie.provider, movie.id).movie.deviceCover ?: throw MetaTubeFailure(404)
        val host = URL(url).host
        require((jav321Enabled && movie.provider == "JAV321" && host in dmmImages) ||
            (javBus && movie.provider == "JavBus" && host == URL(BUS).host) ||
            (missAv && movie.provider == "MissAV" && host == "d.surrit.com" && URL(url).path.endsWith(".jpg")))
        // DMM publishes a small portrait and a full jacket. Keep the front on the right.
        if (host in dmmImages && url.endsWith("ps.jpg")) {
            try {
                front(image(url.dropLast(6) + "pl.jpg"))?.let { return it }
            } catch (error: Exception) {
                if (Thread.currentThread().isInterrupted) throw error
            }
            return image(url)
        }
        val bytes = image(url)
        return front(bytes) ?: bytes
    }

    private fun image(url: String) = http(url) { it.readBounded(3 * 1024 * 1024) }

    private fun front(bytes: ByteArray): ByteArray? {
        val bitmap = decodeAdultPoster(bytes) ?: return null
        try {
            if (bitmap.width <= bitmap.height) return bytes
            val width = (bitmap.height * 2 / 3).coerceAtLeast(1)
            val front = Bitmap.createBitmap(bitmap, bitmap.width - width, 0, width, bitmap.height)
            return try {
                val output = ByteArrayOutputStream()
                if (front.compress(Bitmap.CompressFormat.JPEG, 94, output)) output.toByteArray() else null
            } finally { front.recycle() }
        } finally { bitmap.recycle() }
    }

    private fun page(url: String): Document {
        val app = sites.app
        val browser = app != null && url.startsWith("$MISS/") &&
            app.appearancePreferences().getString(DeviceSource.MissAv.key + "_browser", null) == MISS
        val html = if (browser) BrowserMoviePage.read(requireNotNull(app), url)
            else http(url) { it.readBounded(2 * 1024 * 1024).decodeToString() }
        val doc = Jsoup.parse(html, url)
        if (doc.title().contains("Just a moment", true) || doc.title().contains("Age Verification", true))
            throw MetaTubeFailure(403, site = true, verification = true,
                challenge = sources.firstOrNull { url.startsWith(sites.origin(it) + "/") })
        return doc
    }

    private fun <T> http(address: String, search: String? = null, redirects: Int = 0, read: (HttpURLConnection) -> T): T {
        val url = URL(address)
        require(url.protocol == "https" && url.userInfo == null && url.port == -1)
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 6000
            connection.readTimeout = 10000
            val origin = "https://${url.host}"
            val cookies = mutableListOf<String>()
            if (origin == BUS) {
                require(javBus)
                connection.setRequestProperty("Referer", "$BUS/")
                cookies += "dv=1; age=verified; existmag=all"
            }
            val source = sources.firstOrNull { sites.origin(it) == origin }
            val app = sites.app
            if (source != null && app != null) {
                mobileAgent(app)?.let { connection.setRequestProperty("User-Agent", it) }
                if (app.appearancePreferences().getString(source.key + "_browser", null) == origin)
                    clearanceCookie(address)?.let { cookies += it }
            }
            if (cookies.isNotEmpty()) connection.setRequestProperty("Cookie", cookies.joinToString("; "))
            if (search != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.outputStream.use { it.write(("sn=" + URLEncoder.encode(search, "UTF-8")).toByteArray()) }
            }
            val status = connection.responseCode
            if (connection.getHeaderField("cf-mitigated").equals("challenge", true) ||
                (origin == BUS && connection.getHeaderField("Location")?.contains("/doc/driver-verify") == true))
                throw MetaTubeFailure(status, site = true, verification = true, challenge = source)
            if (origin == MISS && status in 301..303 && redirects < 3) {
                val next = URL(url, connection.getHeaderField("Location") ?: throw MetaTubeFailure(status))
                require(next.host == url.host && next.path.matches(Regex("/(?:dm[0-9]+/)?ja(?:/[a-zA-Z0-9_-]*)?")))
                connection.disconnect()
                return http(next.toString(), redirects = redirects + 1, read = read)
            }
            if (status != 200 && !(search != null && status in listOf(301, 302, 303))) throw MetaTubeFailure(status, site = true,
                retryAfterSeconds = retryAfter(connection.getHeaderField("Retry-After")))
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun candidate(provider: String, id: String, raw: String?, title: String?, cover: String? = null): MetaTubeCandidate? {
        val number = raw?.trim()?.takeIf { it.length in 1..80 } ?: return null
        if (!safeId.matches(id) || title.isNullOrBlank()) return null
        return MetaTubeCandidate(provider, id, metaTubeNumber(number) ?: number, title.trim().take(240), cover, local = true)
    }

    private fun jav321(id: String, doc: Document): MetaTubeMatch {
        val panel = doc.selectFirst(".panel-info") ?: throw MetaTubeFailure(404)
        val labels = panel.select("b").associateBy { it.text() }
        fun value(key: String) = labels[key]?.nextSibling()?.toString()?.trimStart(' ', ':').orEmpty()
        val info = labels["品番"]?.parent() ?: throw MetaTubeFailure(404)
        fun names(path: String) = info.select("a[href^=/$path/]").names()
        val cover = panel.selectFirst(".col-md-3 img")?.absUrl("src")?.replaceFirst("http://", "https://")
        val movie = candidate("JAV321", id, value("品番"), panel.selectFirst("h3")?.ownText(), cover)
            ?: throw MetaTubeFailure(404)
        val summary = panel.select(".panel-body > .row > .col-md-12").firstOrNull { it.ownText().isNotBlank() }
        val actors = info.select("a[href^=/star/]").associate { it.attr("href") to it.text().trim() }
        val portraits = doc.select("a[href^=/star/] img[src]").mapNotNull { img ->
            val name = actors[img.parent()?.attr("href")] ?: return@mapNotNull null
            name to img.absUrl("src").replaceFirst("http://", "https://")
        }.toMap()
        return MetaTubeMatch(movie, summary?.ownText().orEmpty().take(4000), value("配信開始日").take(10),
            minutes(value("収録時間")), names("company").firstOrNull().orEmpty(), names("star"), names("genre"),
            portraits = portraits)
    }

    fun portrait(match: MetaTubeMatch, name: String): ByteArray? {
        val site = sources.firstOrNull { it.label == match.movie.provider } ?: return null
        // Older matches contain names only. Reuse the normal detail parser for those.
        val links = match.portraits ?: details(match.movie).portraits
        val link = links?.get(name) ?: return null
        return when (site) {
            DeviceSource.JavBus -> {
                if (!link.matches(Regex("/pics/actress/[a-zA-Z0-9_-]+[.](jpg|png|webp)"))) return null
                image(BUS + link)
            }
            DeviceSource.Jav321 -> {
                val uri = Uri.parse(link)
                if (uri.host !in dmmImages || uri.path?.startsWith("/mono/actjpgs/") != true) return null
                image(link)
            }
            DeviceSource.MissAv -> missPortrait(link, name)
        }
    }

    // MissAV links to a person page. Its other thumbnails and social preview may be films.
    private fun missPortrait(path: String, name: String): ByteArray? {
        if (!path.matches(Regex("/(?:dm[0-9]+/)?ja/(?:actresses|actors)/[^/?#]+"))) return null
        val profile = page(MISS + path)
        val photo = profile.select("img").firstOrNull { img ->
            img.attr("alt").trim() == name || img.attr("title").trim() == name ||
                img.attr("itemprop") == "image" && img.closest("[itemtype$=/Person]") != null
        } ?: return null
        val url = photo.absUrl("data-src").ifBlank { photo.absUrl("src") }
        val uri = Uri.parse(url)
        if (uri.host !in setOf(Uri.parse(MISS).host, "d.surrit.com", "images.missav.com")) return null
        return image(url)
    }

    private fun bus(id: String, doc: Document): MetaTubeMatch {
        val image = doc.selectFirst("a.bigImage img") ?: throw MetaTubeFailure(404)
        val fields = doc.select(".info > p").associateBy { it.selectFirst("span")?.text()?.trimEnd(':', '：') }
        fun value(key: String) = fields[key]?.text()?.substringAfter(':')?.trim().orEmpty()
        val movie = candidate("JavBus", id, value("品番"), image.attr("title"), image.absUrl("src"))
            ?: throw MetaTubeFailure(404)
        return MetaTubeMatch(movie, "", value("発売日").take(10), minutes(value("収録時間")), value("メーカー"),
            doc.select(".star-name a").names(),
            doc.select("span.genre label a").names(),
            portraits = doc.select("a.avatar-box img[title][src]").mapNotNull { img ->
                val url = Uri.parse(img.absUrl("src"))
                val path = url.path ?: return@mapNotNull null
                if (url.host != Uri.parse(BUS).host || !path.startsWith("/pics/actress/") ||
                    path.endsWith("/nowprinting.gif")) null else img.attr("title").trim() to path
            }.toMap())
    }

    private fun miss(id: String, doc: Document): MetaTubeMatch {
        val label = doc.select("span").firstOrNull { it.ownText() == "品番:" } ?: throw MetaTubeFailure(404)
        val number = label.nextElementSibling()?.text() ?: throw MetaTubeFailure(404)
        val parsed = metaTubeNumber(number) ?: throw MetaTubeFailure(404)
        if (!sameMetaTubeNumber(parsed, id.uppercase())) throw MetaTubeFailure(404)
        val info = label.parent()?.parent() ?: throw MetaTubeFailure(404)
        fun meta(name: String) = doc.selectFirst("meta[property=og:$name]")?.attr("content").orEmpty()
        fun names(paths: String) = info.select(paths).names()
        val title = doc.selectFirst("h1")?.text()?.removePrefix(number)?.trim()
        val movie = candidate("MissAV", id, number, title, meta("image").takeIf { it.isNotBlank() })
            ?: throw MetaTubeFailure(404)
        return MetaTubeMatch(movie, meta("description").trim().take(4000),
            info.selectFirst("time")?.attr("datetime").orEmpty().take(10),
            meta("video:duration").toIntOrNull()?.takeIf { it in 1..108000 }?.let { (it + 30) / 60 },
            names("a[href*=/makers/]").firstOrNull().orEmpty(),
            names("a[href*=/actresses/], a[href*=/actors/]"), names("a[href*=/genres/]"),
            portraits = info.select("a[href*=/actresses/], a[href*=/actors/]").mapNotNull { actor ->
                val uri = Uri.parse(actor.absUrl("href"))
                if (uri.host != Uri.parse(MISS).host) return@mapNotNull null
                actor.text().trim() to (uri.encodedPath ?: return@mapNotNull null)
            }.toMap())
    }

    private fun Elements.names() = eachText().map { it.trim().take(120) }.filter { it.isNotEmpty() }.distinct().take(24)

    private fun minutes(text: String) = text.takeWhile(Char::isDigit).toIntOrNull()?.takeIf { it in 1..1800 }

    private companion object {
        val safeId = Regex("[A-Za-z0-9_-]{1,120}")
        val dmmImages = setOf("pics.dmm.co.jp", "pics.dmm.com")
    }
}


// JAV321 also indexes distributor SKUs such as t2800557. Keep this convention local
// to the source so it cannot change identity comparisons in other catalogues.
internal fun jav321Sku(number: String): String? {
    val prefix = number.substringBefore('-')
    val digits = number.substringAfter('-', "")
    if (prefix.none(Char::isLetter) || !prefix.all(Char::isLetterOrDigit) ||
        digits.length !in 2..5 || !digits.all(Char::isDigit)) return null
    return prefix.lowercase() + digits.padStart(5, '0')
}
