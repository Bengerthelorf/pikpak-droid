package com.snaix.pikpak.library.metatube

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Semaphore
import org.json.JSONArray
import org.json.JSONObject

/** Explicitly selected SDK providers. No login cookies, file paths, tokens or server address
 * cross the JNI boundary. The small registry lets startup and settings avoid loading Go. */
internal object NativeMetaTube {
    val hosts = linkedMapOf(
        "10musume" to "www.10musume.com",
        "1Pondo" to "www.1pondo.tv",
        "AVE" to "www.aventertainments.com",
        "C0930" to "www.c0930.com",
        "Caribbeancom" to "www.caribbeancom.com",
        "CaribbeancomPR" to "www.caribbeancompr.com",
        "DAHLIA" to "dahlia-av.jp",
        "DUGA" to "duga.jp",
        "FALENO" to "faleno.jp",
        "FANZA" to "www.dmm.co.jp",
        "FC2" to "adult.contents.fc2.com",
        "FC2DB" to "fc2db.net",
        "fc2hub" to "javten.com",
        "FC2PPVDB" to "fc2ppvdb.com",
        "Gcolle" to "gcolle.net",
        "Getchu" to "dl.getchu.com",
        "H0930" to "www.h0930.com",
        "H4610" to "www.h4610.com",
        "HeyDouga" to "www.heydouga.com",
        "HEYZO" to "www.heyzo.com",
        "JAV321" to "www.jav321.com",
        "JavBus" to "www.javbus.com",
        "JAVFREE" to "javfree.me",
        "KIN8" to "www.kin8tengoku.com",
        "MGS" to "www.mgstage.com",
        "MURAMURA" to "www.muramura.tv",
        "MYWIFE" to "mywife.cc",
        "PACOPACOMAMA" to "www.pacopacomama.com",
        "Pcolle" to "www.pcolle.com",
        "SOD" to "ec.sod.co.jp",
        "TOKYO-HOT" to "my.tokyo-hot.com",
    )
    val movies by lazy {
        hosts.map { (name, host) ->
            DeviceSource("Go_$name", JSONObject().put("name", name).put("baseUrl", "https://$host"),
                null, builtin = true, trustedBuiltin = false, nativeName = name)
        }
    }
    const val MOVIES = "metadata_native_sources"
    const val ACTORS = "metadata_native_actors"
    private val permits = Semaphore(3, true)
    private val loaded by lazy {
        try {
            System.loadLibrary("metatube")
            true
        } catch (_: LinkageError) { false }
    }
    private external fun query(request: ByteArray): ByteArray?

    private fun request(operation: String, provider: String = "", value: String = ""): Any? {
        if (!loaded) throw IOException("MetaTube SDK unavailable")
        require(value.length <= 240 && value.none(Char::isISOControl))
        val data = JSONObject().put("operation", operation).put("provider", provider).put("value", value)
        permits.acquire()
        val result = try {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            query(data.toString().toByteArray()) ?: throw IOException("Invalid SDK reply")
        } catch (_: LinkageError) {
            throw IOException("Incompatible MetaTube SDK")
        } finally { permits.release() }
        val reply = JSONObject(result.decodeToString())
        if (reply.optBoolean("missing")) return null
        if (!reply.has("data")) throw IOException("Source unavailable")
        return reply.opt("data").takeUnless { it == JSONObject.NULL }
    }

    fun installed(): Map<String, String> {
        val catalog = request("catalog") as JSONObject
        return catalog.keys().asSequence().associateWith { catalog.getString(it) }
    }

    private fun record(source: DeviceSource, raw: JSONObject): JSONObject {
        require(source.nativeName != null && raw.getString("provider") == source.nativeName)
        val cover = listOf("thumb_url", "big_thumb_url", "cover_url", "big_cover_url")
            .firstNotNullOfOrNull { artwork(source, raw.optString(it)) }
        return raw.put("provider", source.provider).put("local", true).put("deviceCover", cover)
    }

    fun search(source: DeviceSource, term: String): List<MetaTubeCandidate> {
        val rows = request("search", requireNotNull(source.nativeName), term) as? JSONArray ?: return emptyList()
        return (0 until minOf(40, rows.length())).mapNotNull { index ->
            val item = rows.optJSONObject(index) ?: return@mapNotNull null
            if (item.optString("provider") != source.nativeName) return@mapNotNull null
            MetaTubeCandidate.from(record(source, item))
        }
    }

    fun details(source: DeviceSource, id: String): MetaTubeMatch {
        require(movieRuleId.matches(id))
        val raw = request("details", requireNotNull(source.nativeName), id) as? JSONObject ?: throw MetaTubeFailure(404)
        val match = MetaTubeMatch.from(record(source, raw)) ?: throw MetaTubeFailure(404)
        require(match.movie.id == id)
        return match.copy(stills = match.stills.mapNotNull { artwork(source, it) })
    }

    fun actor(name: String): ByteArray? {
        if (name.isBlank() || name.length > 120) return null
        val results = request("actor", "Gfriends", name) as? JSONArray ?: return null
        val first = (0 until results.length()).firstNotNullOfOrNull {
            results.optString(it).takeIf { link -> link.startsWith("https://raw.githubusercontent.com/gfriends/gfriends/master/Content/") }
        } ?: return null
        return image(first)
    }

    // Validate at both parse and use. A persisted value is never authority to contact a host.
    fun artwork(source: DeviceSource, value: String?): String? {
        val host = hosts[source.nativeName]?.removePrefix("www.") ?: return null
        val url = value?.takeIf { it.length in 1..2048 } ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val domain = uri.host ?: return null
        if (uri.scheme != "https" || uri.rawAuthority != domain || uri.rawFragment != null ||
            !publicRuleHost(domain) || uri.normalize().rawPath != uri.rawPath) return null
        val allowed = domain == host || domain.endsWith(".$host") || when (source.nativeName) {
            "JAV321", "FANZA", "JavBus", "JAVFREE" -> domain in setOf("pics.dmm.co.jp", "pics.dmm.com", "awsimgsrc.dmm.co.jp")
            "FC2", "FC2DB", "FC2PPVDB", "fc2hub" -> domain.endsWith(".fc2.com") || domain.endsWith(".fc2content.net")
            "MGS" -> domain.endsWith(".mgstage.com") || domain.endsWith(".mgstage.jp")
            else -> false
        }
        return uri.toASCIIString().takeIf { allowed }
    }

    fun image(source: DeviceSource, url: String): ByteArray =
        image(artwork(source, url) ?: throw MetaTubeFailure(404))

    private fun image(url: String): ByteArray {
        val uri = URI(url)
        requirePublicAddresses(uri.host)
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 6000
            connection.readTimeout = 9000
            connection.setRequestProperty("Accept", "image/*")
            if (connection.responseCode != 200) throw MetaTubeFailure(connection.responseCode, site = true)
            return connection.readBounded(3 * 1024 * 1024)
        } finally { connection.disconnect() }
    }
}
