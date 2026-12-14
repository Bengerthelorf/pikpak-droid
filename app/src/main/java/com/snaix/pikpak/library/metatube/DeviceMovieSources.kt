package com.snaix.pikpak.library.metatube

import android.graphics.Bitmap
import android.util.LruCache
import com.snaix.pikpak.library.metadata.decodeAdultPoster
import com.snaix.pikpak.settings.DeviceSites
import java.io.ByteArrayOutputStream
import java.io.IOException

internal class DeviceMovieSources(sources: Set<DeviceSource>, private val sites: DeviceSites = DeviceSites()) {
    private val catalogs = sources.map { MovieRuleTransport(it, sites) }.sortedBy { it.rule.priority }
    private val providers = catalogs.associateBy { it.source.provider }
    private val cache = LruCache<Pair<String, String>, MetaTubeMatch>(32)

    fun search(term: String, manual: Boolean): List<MetaTubeCandidate> {
        require(term.length in 1..240 && term.none(Char::isISOControl))
        val found = mutableListOf<MetaTubeCandidate>()
        val number = metaTubeNumber(term)
        var failure: Exception? = null
        for (catalog in catalogs) {
            val search = catalog.rule.search
            val run = when (search.condition) {
                "numberOrEmpty" -> number != null || found.isEmpty()
                "numberIfMissing" -> number != null && (manual || found.none { sameMetaTubeNumber(it.number, number) })
                else -> true
            }
            if (!run) continue
            try {
                when (search.mode) {
                    "list" -> {
                        val page = requireNotNull(search.list)
                        val rows = catalog.page(page, "query", term).candidates(page, catalog.source.provider)
                        found += rows.map { movie ->
                            movie.copy(deviceCover = catalog.allowedUrl(movie.deviceCover, catalog.rule.cover))
                        }
                    }
                    "redirect" -> {
                        val id = catalog.redirectId(search, term) ?: paddedSku(number, catalog.rule.skuPadding)?.let {
                            catalog.redirectId(search, it)
                        }
                        if (id != null) found += requestedNumber(catalog, details(catalog, id).movie, number)
                    }
                    "detail" -> if (number != null) found += details(catalog, number.lowercase()).movie
                }
            } catch (error: Exception) {
                if (Thread.currentThread().isInterrupted) throw error
                if (error !is MetaTubeFailure || error.status != 404) failure = error
            }
        }
        if (found.isEmpty()) failure?.let { throw it }
        return found.distinctBy { it.provider to it.id }
    }

    fun details(movie: MetaTubeCandidate): MetaTubeMatch {
        val catalog = providers[movie.provider] ?: throw IOException("Source unavailable on device")
        val match = details(catalog, movie.id)
        return match.copy(movie = requestedNumber(catalog, match.movie, movie.number))
    }

    // Preserve the user's number only when the returned distributor SKU reproduces it.
    private fun requestedNumber(catalog: MovieRuleTransport, movie: MetaTubeCandidate, requested: String?): MetaTubeCandidate {
        val sku = paddedSku(requested, catalog.rule.skuPadding) ?: return movie
        return if (movie.number.replace("-", "").equals(sku, true)) movie.copy(number = requireNotNull(requested)) else movie
    }

    private fun details(catalog: MovieRuleTransport, id: String): MetaTubeMatch {
        require(movieRuleId.matches(id))
        val key = catalog.source.provider to id
        cache.get(key)?.let { return it }
        val page = catalog.rule.details
        val parsed = catalog.page(page, "id", id).details(page, catalog.source.provider, id)
        val match = parsed.copy(
            movie = parsed.movie.copy(deviceCover = catalog.allowedUrl(parsed.movie.deviceCover, catalog.rule.cover)),
            portraits = parsed.portraits?.mapNotNull { (name, url) -> catalog.storedPortrait(url)?.let { name to it } }?.toMap(),
        )
        sites.lookupSucceeded(catalog.source)
        cache.put(key, match)
        return match
    }

    fun cover(movie: MetaTubeCandidate): ByteArray {
        val catalog = providers[movie.provider] ?: throw IOException("Source unavailable on device")
        val policy = catalog.rule.cover
        val url = catalog.allowedUrl(movie.deviceCover, policy)
            ?: details(catalog, movie.id).movie.deviceCover ?: throw MetaTubeFailure(404)
        val prefer = policy.prefer
        if (prefer != null && url.endsWith(prefer.first)) {
            val preferred = catalog.allowedUrl(url.removeSuffix(prefer.first) + prefer.second, policy)
            if (preferred != null) try {
                val bytes = catalog.image(preferred)
                if (policy.crop != "front") return bytes
                front(bytes)?.let { return it }
            } catch (error: Exception) {
                if (Thread.currentThread().isInterrupted) throw error
            }
            return catalog.image(url)
        }
        val bytes = catalog.image(url)
        return if (policy.crop == "front") front(bytes) ?: bytes else bytes
    }

    fun portrait(match: MetaTubeMatch, name: String): ByteArray? {
        val catalog = providers[match.movie.provider] ?: return null
        // Older matches contain names only. Fetch their detail page to recover links.
        val links = match.portraits ?: details(match.movie).portraits
        val link = links?.get(name) ?: return null
        val profile = catalog.rule.profile
        val raw = if (profile == null) link else {
            val url = catalog.allowedUrl(link, profile.address) ?: return null
            catalog.profile(url).profilePhoto(profile, name) ?: return null
        }
        return catalog.allowedUrl(raw, catalog.rule.portrait)?.let(catalog::image)
    }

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
}

private fun paddedSku(number: String?, width: Int): String? {
    if (number == null || width == 0) return null
    val prefix = number.substringBefore('-')
    val digits = number.substringAfter('-', "")
    if (prefix.none(Char::isLetter) || !prefix.all(Char::isLetterOrDigit) ||
        digits.length !in 2..width || !digits.all(Char::isDigit)) return null
    return prefix.lowercase() + digits.padStart(width, '0')
}
