package com.snaix.pikpak.library.metatube

import android.net.Uri
import com.snaix.pikpak.library.theporndb.retryAfter
import com.snaix.pikpak.settings.DeviceSites
import com.snaix.pikpak.settings.clearanceCookie
import com.snaix.pikpak.settings.mobileAgent
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder

// The rule controls only the request path and optional URL-encoded form fields.
// Existing browser permissions are device-local and apply only to trusted builtins.
internal class MovieRuleTransport(val source: DeviceSource, private val sites: DeviceSites) {
    val rule = requireNotNull(source.compiledRule)
    val origin = sites.origin(source)
    private val host = URI(origin).host
    private val base = origin + (sites.hosts[source]?.substringAfter('/', "")?.takeIf(String::isNotEmpty)
        ?.let { "/" + it.trimEnd('/') } ?: rule.basePath)
    private val trusted get() = source.trustedBuiltin && sites.trustedOrigin(source)
    private val missBrowser get() = trusted && source == DeviceSource.MissAv

    private fun endpoint(request: RuleRequest, variable: String, input: String): String {
        require(input.length in 1..240 && input.none(Char::isISOControl))
        val url = URI(base + request.path.replace("{$variable}", Uri.encode(input)))
        require(url.scheme == "https" && url.rawAuthority == host)
        return url.toASCIIString()
    }

    private fun form(request: RuleRequest, variable: String, input: String) = request.form.takeIf { it.isNotEmpty() }
        ?.entries?.joinToString("&") { (key, template) ->
            URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(template.replace("{$variable}", input), "UTF-8")
        }

    fun redirectId(search: MovieRuleSearch, query: String): String? {
        val request = requireNotNull(search.redirect)
        val address = endpoint(request, "query", query)
        val location = http(address, form(request, "query", query), returnRedirect = true) { connection ->
            connection.getHeaderField("Location")?.takeIf { connection.responseCode in 301..303 }
        } ?: return null
        val uri = resolveRuleUrl(address, location) ?: return null
        val prefix = requireNotNull(search.redirectPrefix)
        if (uri.scheme != "https" || uri.rawAuthority != host || !uri.rawPath.startsWith(prefix)) return null
        return uri.rawPath.removePrefix(prefix).takeIf(movieRuleId::matches)
    }

    fun page(page: MovieRulePage, variable: String, input: String): MovieRuleDocument =
        document(endpoint(page.request, variable, input), form(page.request, variable, input), page.json)

    fun profile(address: String) = document(address, null, false)

    private fun document(address: String, form: String?, json: Boolean): MovieRuleDocument {
        require(URI(address).rawAuthority == host)
        val app = sites.app
        val useBrowser = !json && form == null && missBrowser && app != null &&
            SourceCatalog.preferences(app).getString(source.key + "_browser", null) == origin
        val (body, location) = if (useBrowser) BrowserMoviePage.read(requireNotNull(app), address) to address
            else http(address, form) { it.readBounded(2 * 1024 * 1024).decodeToString() to it.url.toString() }
        val doc = MovieRuleDocument(body, location, json)
        if (!json && listOf("Just a moment", "Age Verification").any { doc.title().contains(it, true) })
            throw MetaTubeFailure(403, site = true, verification = trusted, challenge = source.takeIf { trusted })
        return doc
    }

    fun allowedUrl(value: String?, policy: RuleUrlPolicy): String? {
        var uri = resolveRuleUrl("$origin/", value ?: return null) ?: return null
        if (policy.upgradeHttp && uri.scheme == "http")
            uri = URI(uri.toASCIIString().replaceFirst("http:", "https:"))
        return uri.takeIf { policy.accepts(it, host) }?.toASCIIString()
    }

    fun storedPortrait(value: String): String? {
        val url = allowedUrl(value, rule.profile?.address ?: rule.portrait) ?: return null
        // Keep on-site links portable when the user changes a mirror.
        return url.removePrefix(origin).takeIf { url.startsWith("$origin/") } ?: url
    }

    fun image(url: String) = http(url, follow = false) { it.readBounded(3 * 1024 * 1024) }

    private fun <T> http(address: String, body: String? = null, returnRedirect: Boolean = false,
                         follow: Boolean = true, redirects: Int = 0, read: (HttpURLConnection) -> T): T {
        val uri = URI(address)
        require(uri.scheme == "https" && uri.host != null && uri.rawAuthority == uri.host && publicRuleHost(uri.host))
        if (!trusted) requirePublicAddresses(uri.host)
        val localBuiltin = trusted && uri.host == host
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 6000
            connection.readTimeout = 10000
            if (localBuiltin) {
                val cookies = mutableListOf<String>()
                if (source == DeviceSource.JavBus) {
                    connection.setRequestProperty("Referer", "$origin/")
                    cookies += "dv=1; age=verified; existmag=all"
                }
                sites.app?.let { app ->
                    mobileAgent(app)?.let { connection.setRequestProperty("User-Agent", it) }
                    if (SourceCatalog.preferences(app).getString(source.key + "_browser", null) == origin)
                        clearanceCookie(address)?.let { cookies += it }
                }
                if (cookies.isNotEmpty()) connection.setRequestProperty("Cookie", cookies.joinToString("; "))
            }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val location = connection.getHeaderField("Location")
            if (connection.getHeaderField("cf-mitigated").equals("challenge", true) ||
                (localBuiltin && source == DeviceSource.JavBus && location?.contains("/doc/driver-verify") == true))
                throw MetaTubeFailure(status, site = true, verification = localBuiltin, challenge = source.takeIf { localBuiltin })
            if (follow && !returnRedirect && body == null && redirects < 3 && status in listOf(301, 302, 303, 307, 308)) {
                val next = resolveRuleUrl(address, location.orEmpty()) ?: throw MetaTubeFailure(status, site = true)
                require(next.scheme == "https" && next.rawAuthority == uri.rawAuthority && next.rawFragment == null)
                if (localBuiltin && source == DeviceSource.MissAv) {
                    require(next.path.matches(Regex("/(?:dm[0-9]+/)?ja(?:/[a-zA-Z0-9_-]*)?")))
                } else if (localBuiltin) throw MetaTubeFailure(status, site = true)
                connection.disconnect()
                return http(next.toASCIIString(), redirects = redirects + 1, read = read)
            }
            if (status != 200 && !(returnRedirect && status in 301..303)) throw MetaTubeFailure(status, site = true,
                retryAfterSeconds = retryAfter(connection.getHeaderField("Retry-After")))
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }
}

internal fun requirePublicAddresses(host: String) {
    val addresses = InetAddress.getAllByName(host)
    require(addresses.isNotEmpty() && addresses.all { ip ->
        val bytes = ip.address.map { it.toInt() and 255 }
        !ip.isAnyLocalAddress && !ip.isLoopbackAddress && !ip.isLinkLocalAddress && !ip.isSiteLocalAddress &&
            !ip.isMulticastAddress && when (bytes.size) {
                4 -> bytes[0] in 1..223 &&
                    !(bytes[0] == 100 && bytes[1] in 64..127) &&
                    !(bytes[0] == 198 && bytes[1] in 18..19) &&
                    !(bytes[0] == 192 && bytes[1] == 0 && bytes[2] == 0)
                16 -> bytes[0] in 0x20..0x3f
                else -> false
            }
    }) { "Website must resolve to a public address" }
}
