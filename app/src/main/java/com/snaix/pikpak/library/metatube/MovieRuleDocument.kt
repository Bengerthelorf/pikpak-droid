package com.snaix.pikpak.library.metatube

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

// Selection happens within the current result row. All JSON traversal uses plain
// object keys and array iteration. There is no scripting or expression evaluator.
internal class MovieRuleDocument(body: String, private val address: String, json: Boolean) {
    private val root: Any = if (json) {
        checkRuleJsonDepth(body)
        JSONTokener(body).nextValue().also { require(it is JSONObject || it is JSONArray) }
    } else Jsoup.parse(body, address)

    fun title() = (root as? Element)?.selectFirst("title")?.text().orEmpty()

    private fun select(node: Any, path: String): Sequence<Any> {
        if (node is Element) return if (path.isEmpty()) sequenceOf(node) else node.selectStream(path).iterator().asSequence()
        var nodes = expand(node)
        if (path.isNotEmpty()) for (key in path.split('.')) {
            nodes = nodes.take(256).flatMap { value -> expand((value as? JSONObject)?.opt(key)) }
        }
        return nodes
    }

    private fun expand(value: Any?): Sequence<Any> = when (value) {
        null, JSONObject.NULL -> emptySequence()
        is JSONArray -> (0 until minOf(256, value.length())).asSequence().mapNotNull { value.opt(it) }
        else -> sequenceOf(value)
    }

    private fun context(row: Any, rule: RuleContext?): Any? {
        if (rule == null) return row
        var element = select(row, rule.select).filterIsInstance<Element>().firstOrNull {
            rule.textEquals == null || it.ownText() == rule.textEquals
        } ?: return null
        repeat(rule.parents) { element = element.parent() ?: return null }
        return element
    }

    private fun values(field: RuleField, current: Any?): Sequence<String> {
        if (current == null) return emptySequence()
        return select(current, field.select).mapNotNull { value ->
            val raw = when (value) {
                is Element -> when {
                    field.attrs.isNotEmpty() -> field.attrs.firstNotNullOfOrNull { attr ->
                        val result = if (field.asType == "url" || field.asType == "lastPathSegment") value.absUrl(attr) else value.attr(attr)
                        result.takeIf(String::isNotBlank)
                    }
                    field.read == "ownText" -> value.ownText()
                    field.read == "nextText" -> (value.nextSibling() as? TextNode)?.text()
                    else -> value.text()
                }
                is String, is Number -> value.toString()
                else -> null
            }?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val text = if (field.afterColon) {
                val colon = raw.indexOfFirst { it == ':' || it == '：' }
                raw.substring(colon + 1).trim()
            } else raw
            when (field.asType) {
                "url" -> resolveRuleUrl(address, text)?.toASCIIString()
                "lastPathSegment" -> resolveRuleUrl(address, text)?.path?.substringAfterLast('/')
                else -> text
            }?.takeIf(String::isNotBlank)
        }
    }

    private inner class Fields(private val page: MovieRulePage, private val row: Any) {
        val scope = context(row, page.context)
        private fun read(name: String): Sequence<String> {
            val field = page.fields[name] ?: return emptySequence()
            return values(field, if (field.fromContext) scope else row)
        }
        fun first(name: String) = read(name).firstOrNull().orEmpty()
        fun names(name: String) = read(name).map { it.take(120) }.distinct().take(24).toList()
        fun stills() = read("stills").take(64).mapNotNull { resolveRuleUrl(address, it)?.toASCIIString() }
            .filter { it.length <= 2048 }.distinct().take(24).toList()
        fun movie(provider: String, id: String): MetaTubeCandidate? {
            val raw = first("number").takeIf { it.length in 1..80 && it.none(Char::isISOControl) } ?: return null
            val number = metaTubeNumber(raw) ?: raw
            val title = first("title").let { if (page.stripNumber) it.removePrefix(raw).trim() else it }
            if (!movieRuleId.matches(id) || title.isBlank() || page.matchId && !sameMetaTubeNumber(number, id.uppercase())) return null
            val cover = resolveRuleUrl(address, first("cover"))?.toASCIIString()
            return MetaTubeCandidate(provider, id, number, title.take(240), cover, local = true)
        }
    }

    fun candidates(page: MovieRulePage, provider: String): List<MetaTubeCandidate> =
        select(root, requireNotNull(page.items)).take(200).toList().let { rows ->
            rows.mapNotNull { row ->
                val fields = Fields(page, row)
                fields.movie(provider, fields.first("id"))
            }.also { require(rows.isEmpty() || it.isNotEmpty()) { "Invalid result fields" } }
        }

    fun details(page: MovieRulePage, provider: String, id: String): MetaTubeMatch {
        val fields = Fields(page, root)
        val movie = requireNotNull(fields.movie(provider, id)) { "Invalid detail fields" }
        val duration = fields.first("duration").takeWhile(Char::isDigit).toIntOrNull()?.let {
            if (page.durationUnit == "seconds") it.takeIf { s -> s in 1..108000 }?.let { s -> (s + 30) / 60 }
            else it.takeIf { m -> m in 1..1800 }
        }
        val photos = page.portraits?.let { extractPortraits(it, fields.scope) }
        return MetaTubeMatch(movie, fields.first("summary").take(4000), fields.first("release").take(10),
            duration, fields.first("studio").take(120), fields.names("cast"), fields.names("genres"), portraits = photos,
            stills = fields.stills().filterNot { it == movie.deviceCover },
            director = fields.first("director").take(120), series = fields.first("series").take(120))
    }

    private fun extractPortraits(rule: RulePortraits, scope: Any?): Map<String, String> {
        val names = rule.nameItems?.let { items ->
            val source = if (rule.namesFromContext) scope ?: return emptyMap() else root
            select(source, items).take(128).mapNotNull { row ->
                val key = values(requireNotNull(rule.nameKey), row).firstOrNull() ?: return@mapNotNull null
                val name = values(rule.name, row).firstOrNull() ?: return@mapNotNull null
                key to name
            }.toMap()
        }
        val source = if (rule.fromContext) scope ?: return emptyMap() else root
        return select(source, rule.items).take(128).mapNotNull { row ->
            val name = if (names == null) values(rule.name, row).firstOrNull() else
                values(requireNotNull(rule.key), row).firstOrNull()?.let(names::get)
            val link = values(rule.url, row).firstOrNull() ?: return@mapNotNull null
            if (name == null) null else resolveRuleUrl(address, link)?.toASCIIString()?.let { name.take(120) to it }
        }.take(24).toMap()
    }

    fun profilePhoto(rule: RuleProfile, name: String): String? {
        val photo = select(root, rule.images).filterIsInstance<Element>().firstOrNull { image ->
            rule.nameAttrs.any { image.attr(it).trim() == name } ||
                (rule.matchSelector != null && image.`is`(rule.matchSelector) &&
                    (rule.ancestor == null || image.closest(rule.ancestor) != null))
        } ?: return null
        return values(rule.url, photo).firstOrNull()?.let { resolveRuleUrl(address, it)?.toASCIIString() }
    }
}

internal fun resolveRuleUrl(base: String, raw: String): URI? {
    if (raw.isBlank() || raw.length > 2048 || raw.any(Char::isISOControl) || '\\' in raw) return null
    return runCatching { URI(base).resolve(URI(raw)) }.getOrNull()
}

// Reject deeply nested responses before Android's recursive JSONTokener sees them.
internal fun checkRuleJsonDepth(body: String) {
    var depth = 0
    var quoted = false
    var escaped = false
    for (c in body) {
        if (quoted) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') quoted = false
        } else when (c) {
            '"' -> quoted = true
            // Android's lenient parser accepts single-quoted strings and comments.
            // The simple depth scanner below describes standard JSON only.
            '\'', '/', '#' -> throw IllegalArgumentException("Invalid JSON response")
            '{', '[' -> require(++depth <= 48) { "JSON response too deep" }
            '}', ']' -> require(--depth >= 0)
        }
    }
    require(depth == 0 && !quoted)
}
