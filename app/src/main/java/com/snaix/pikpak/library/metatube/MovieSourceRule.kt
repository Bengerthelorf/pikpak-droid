package com.snaix.pikpak.library.metatube

import java.net.URI
import org.json.JSONObject
import org.jsoup.Jsoup

internal val movieRuleId = Regex("[A-Za-z0-9_-]{1,120}")
private val ruleHost = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")
private val attribute = Regex("[a-zA-Z_][a-zA-Z0-9_.:-]{0,63}")
private val jsonPath = Regex("""(?:[a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9_-]+){0,15})?""")

internal fun publicRuleHost(host: String) = host.length <= 253 && ruleHost.matches(host) &&
    listOf(".local", ".localhost", ".internal", ".lan", ".home", ".test", ".invalid", ".onion").none(host::endsWith)

internal fun validateSourceRule(json: JSONObject): MovieSourceRule {
    json.allowKeys("schemaVersion", "id", "name", "baseUrl", "test", "priority", "skuPadding", "search", "details", "artwork")
    require(json.get("schemaVersion") == 1) { "schemaVersion must be 1" }
    require(json.getString("id").matches(Regex("[a-z][a-z0-9_-]{0,31}"))) { "Invalid source id" }
    json.text("name", 64)
    val base = URI(json.text("baseUrl", 2048))
    require(base.scheme == "https" && base.host != null && publicRuleHost(base.host) && base.rawAuthority == base.host &&
        base.query == null && base.fragment == null && safeRulePath(base.rawPath)) { "Invalid HTTPS baseUrl" }
    json.child("test")?.let(SourceTest::parse)
    return MovieSourceRule(json)
}

internal data class SourceTest(val query: String, val expectedNumber: String, val fallback: SourceTest? = null) {
    fun json(): JSONObject = JSONObject().put("query", query).put("expectedNumber", expectedNumber)
        .apply { fallback?.let { put("fallback", it.json()) } }

    companion object {
        fun parse(value: JSONObject): SourceTest {
            value.allowKeys("query", "expectedNumber", "fallback")
            val query = requireNotNull(metaTubeQuery(value.text("query", 240)))
            val number = value.text("expectedNumber", 80)
            require(metaTubeNumber(number) != null) { "Invalid test.expectedNumber" }
            val fallback = value.child("fallback")?.let {
                require(!it.has("fallback"))
                parse(it).also { next -> require(next.query != query) }
            }
            return SourceTest(query, number, fallback)
        }
    }
}

private fun JSONObject.allowKeys(vararg allowed: String) {
    for (key in keys()) require(key in allowed) { "Unknown rule key: $key" }
}

private fun JSONObject.child(key: String): JSONObject? = if (has(key)) getJSONObject(key) else null

private fun JSONObject.text(key: String, limit: Int): String =
    (get(key) as? String)?.takeIf { it.isNotBlank() && it.length <= limit && it.none(Char::isISOControl) }
        ?: throw IllegalArgumentException("Invalid $key")

private fun JSONObject.strings(key: String, limit: Int = 16): List<String> {
    if (!has(key)) return emptyList()
    val list = getJSONArray(key)
    require(list.length() in 1..limit) { "Invalid $key list" }
    return (0 until list.length()).map {
        (list.get(it) as? String)?.takeIf { s -> s.isNotBlank() && s.length <= 256 && s.none(Char::isISOControl) }
            ?: throw IllegalArgumentException("Invalid $key value")
    }
}

private fun JSONObject.choice(key: String, default: String, vararg choices: String) =
    if (!has(key)) default else text(key, 64).also { require(it in choices) { "Unknown $key: $it" } }

private fun JSONObject.flag(key: String) = if (!has(key)) false else get(key) as? Boolean
    ?: throw IllegalArgumentException("Invalid $key")

private fun JSONObject.integer(key: String, default: Int, range: IntRange): Int {
    if (!has(key)) return default
    return (get(key) as? Int)?.takeIf { it in range } ?: throw IllegalArgumentException("Invalid $key")
}

internal fun safeRulePath(path: String) = !path.contains('\\') && !path.contains("//") &&
    path.split('/').none { it == ".." || it == "." } &&
    !Regex("(?i)%2e|%2f|%5c|%00|%0d|%0a").containsMatchIn(path)

private fun selector(css: String): String {
    require(css.length in 1..256 && css.none(Char::isISOControl) && css.count { it == '(' } <= 3 &&
        css.count { it == ',' } <= 7 && !css.contains("~=")) { "Invalid CSS selector" }
    // Jsoup also accepts regex, XPath and nested selectors. The rule language permits
    // simple CSS plus these two bounded, literal-text/child predicates.
    val outsideAttributes = css.replace(Regex("""\[[^\[\]]*]"""), "")
    require(Regex(""":([\w-]+)""").findAll(outsideAttributes).all { it.groupValues[1] in setOf("containsOwn", "has") } &&
        !css.contains('\\') && !css.contains("/*") && !css.contains("::")) { "Unsupported CSS selector" }
    Jsoup.parse("").select(css)
    return css
}

private fun locator(text: String, json: Boolean) = if (json) text.also {
    require(it.length <= 256 && jsonPath.matches(it)) { "Invalid JSON path" }
} else selector(text)

internal class RuleField(obj: JSONObject, json: Boolean) {
    val select = if (json) locator(obj.getString("path"), true)
        else if (obj.has("select")) selector(obj.text("select", 256)) else ""
    val attrs = if (obj.has("attr")) listOf(obj.text("attr", 64)) else obj.strings("attrs", 4)
    val read = obj.choice("read", "text", "text", "ownText", "nextText")
    val asType = obj.choice("as", "text", "text", "url", "lastPathSegment")
    val afterColon = obj.flag("afterColon")
    val fromContext = obj.flag("fromContext")
    init {
        if (json) obj.allowKeys("path", "as", "afterColon")
        else obj.allowKeys("select", "attr", "attrs", "read", "as", "afterColon", "fromContext")
        require(attrs.all(attribute::matches) && !(obj.has("attr") && obj.has("attrs")) && !(json && attrs.isNotEmpty()))
    }
}

internal class RuleRequest(obj: JSONObject, variable: String) {
    val path = obj.text("path", 1024)
    val form = obj.child("form")?.let { values ->
        require(values.length() in 1..8)
        values.keys().asSequence().associateWith { key ->
            require(attribute.matches(key))
            values.text(key, 240)
        }
    }.orEmpty()
    init {
        require(path.startsWith('/') && safeRulePath(path.substringBefore('?')) && !path.contains('#'))
        for (value in listOf(path) + form.values) {
            val literal = value.replace("{$variable}", "x")
            require('{' !in literal && '}' !in literal) { "Unknown request placeholder" }
        }
        val uri = URI(path.replace("{$variable}", "x"))
        require(uri.rawAuthority == null && uri.scheme == null && uri.fragment == null)
    }
}

internal class RuleContext(obj: JSONObject) {
    val select = selector(obj.text("select", 256))
    val textEquals = if (obj.has("textEquals")) obj.text("textEquals", 120) else null
    val parents = obj.integer("parents", 0, 0..4)
    init { obj.allowKeys("select", "textEquals", "parents") }
}

internal class RulePortraits(obj: JSONObject, json: Boolean) {
    val fromContext = obj.flag("fromContext")
    val items = locator(obj.getString("items"), json)
    val url = RuleField(obj.getJSONObject("url"), json)
    val names = obj.child("namesByKey")
    val name = RuleField((names ?: obj).getJSONObject("name"), json)
    val key = names?.let { RuleField(obj.getJSONObject("key"), json) }
    val nameItems = names?.let { locator(it.getString("items"), json) }
    val nameKey = names?.let { RuleField(it.getJSONObject("key"), json) }
    val namesFromContext = names?.flag("fromContext") == true
    init {
        if (names == null) obj.allowKeys("items", "fromContext", "url", "name")
        else {
            obj.allowKeys("items", "fromContext", "url", "key", "namesByKey")
            names.allowKeys("items", "fromContext", "key", "name")
        }
    }
}

internal class MovieRulePage(obj: JSONObject, isList: Boolean) {
    val json = obj.choice("format", "html", "html", "json") == "json"
    val request = RuleRequest(obj, if (isList) "query" else "id")
    val items = if (isList) locator(obj.getString("items"), json) else null
    val context = obj.child("context")?.let(::RuleContext)
    val fields = obj.getJSONObject("fields").let { values ->
        val allowed = setOf("id", "number", "title", "cover", "summary", "release", "duration", "studio", "cast", "genres") +
            if (isList) emptySet() else setOf("stills", "director", "series")
        require(values.has("number") && values.has("title") && (!isList || values.has("id"))) { "Missing movie fields" }
        values.keys().asSequence().associateWith { key ->
            require(key in allowed) { "Unknown movie field $key" }
            RuleField(values.getJSONObject(key), json)
        }
    }
    val portraits = obj.child("portraits")?.let { RulePortraits(it, json) }
    val durationUnit = obj.choice("durationUnit", "minutes", "minutes", "seconds")
    val stripNumber = obj.flag("stripNumberFromTitle")
    val matchId = obj.flag("requireNumberEqualsId")
    init {
        if (isList) obj.allowKeys("format", "mode", "when", "path", "form", "fields", "context", "items")
        else obj.allowKeys("format", "path", "form", "fields", "context", "portraits", "durationUnit",
            "stripNumberFromTitle", "requireNumberEqualsId")
        require(!json || context == null) { "context requires HTML" }
    }
}

internal class MovieRuleSearch(obj: JSONObject) {
    val mode = obj.choice("mode", "list", "list", "redirect", "detail")
    val condition = obj.choice("when", "always", "always", "numberOrEmpty", "numberIfMissing")
    val list = if (mode == "list") MovieRulePage(obj, true) else null
    val redirect = if (mode == "redirect") RuleRequest(obj, "query") else null
    val redirectPrefix = redirect?.let { obj.text("redirectPrefix", 128).also { prefix ->
        require(prefix.startsWith('/') && prefix.endsWith('/') && safeRulePath(prefix) && '?' !in prefix && '#' !in prefix)
    } }
    init {
        if (mode == "detail") obj.allowKeys("mode", "when")
        if (mode == "redirect") obj.allowKeys("mode", "when", "path", "form", "redirectPrefix")
    }
}

internal class RuleUrlPolicy(obj: JSONObject?) {
    val hosts = obj?.strings("hosts")?.ifEmpty { listOf("@site") } ?: listOf("@site")
    val paths = obj?.strings("paths").orEmpty()
    val suffixes = obj?.strings("suffixes").orEmpty()
    val upgradeHttp = obj?.flag("upgradeHttp") == true
    val crop = obj?.choice("crop", "none", "none", "front") ?: "none"
    val prefer = obj?.child("preferSuffix")?.let { it.text("from", 24) to it.text("to", 24) }
    init {
        obj?.allowKeys("hosts", "paths", "suffixes", "upgradeHttp", "crop", "preferSuffix")
        obj?.child("preferSuffix")?.allowKeys("from", "to")
        require(hosts.all { it == "@site" || publicRuleHost(it) })
        require(suffixes.all { it.matches(Regex("[.][a-zA-Z0-9]{1,8}")) })
        require(paths.all { it.startsWith('/') && safeRulePath(it) && it.split('/').all { part ->
            part == "*" || part == "dm#" || part.matches(Regex("[a-zA-Z0-9_.-]*"))
        } })
        require(prefer == null || listOf(prefer.first, prefer.second).all { it.matches(Regex("[a-zA-Z0-9_.-]+")) })
    }

    fun accepts(uri: URI, siteHost: String): Boolean {
        if (uri.scheme != "https" || uri.host == null || uri.rawAuthority != uri.host || uri.rawFragment != null ||
            !safeRulePath(uri.rawPath) || hosts.none { it == uri.host || it == "@site" && uri.host == siteHost }) return false
        if (suffixes.isNotEmpty() && suffixes.none { uri.rawPath.endsWith(it, true) }) return false
        if (paths.isEmpty()) return true
        val actual = uri.rawPath.split('/')
        return paths.any { pattern ->
            val segments = pattern.split('/')
            segments.size == actual.size && segments.indices.all { i ->
                when (segments[i]) {
                    "*" -> actual[i].isNotEmpty()
                    "dm#" -> actual[i].matches(Regex("dm[0-9]{1,8}"))
                    else -> segments[i] == actual[i]
                }
            }
        }
    }
}

internal class RuleProfile(obj: JSONObject) {
    val address = RuleUrlPolicy(obj.getJSONObject("address"))
    val images = selector(obj.text("items", 256))
    val nameAttrs = obj.strings("nameAttrs", 4)
    val matchSelector = if (obj.has("matchSelector")) selector(obj.text("matchSelector", 256)) else null
    val ancestor = if (obj.has("ancestor")) selector(obj.text("ancestor", 256)) else null
    val url = RuleField(obj.getJSONObject("url"), false)
    init {
        obj.allowKeys("address", "items", "nameAttrs", "matchSelector", "ancestor", "url")
        require(address.hosts == listOf("@site") && address.paths.isNotEmpty())
        require(nameAttrs.all(attribute::matches) && (nameAttrs.isNotEmpty() || matchSelector != null))
    }
}

internal class MovieSourceRule(obj: JSONObject) {
    val basePath = URI(obj.getString("baseUrl")).rawPath.trimEnd('/')
    val priority = obj.integer("priority", 50, 0..1000)
    val skuPadding = obj.integer("skuPadding", 0, 0..8)
    val search = MovieRuleSearch(obj.getJSONObject("search"))
    val details = MovieRulePage(obj.getJSONObject("details"), false)
    private val artwork = obj.child("artwork")
    val cover = RuleUrlPolicy(artwork?.child("cover"))
    val portrait = RuleUrlPolicy(artwork?.child("portrait"))
    val still = RuleUrlPolicy(artwork?.child("still"))
    val profile = artwork?.child("profile")?.let(::RuleProfile)
    init { artwork?.allowKeys("cover", "portrait", "profile", "still") }
}
