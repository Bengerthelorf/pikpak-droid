package com.snaix.pikpak.player.danmaku

import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.library.LibraryPresentation
import com.snaix.pikpak.library.tmdb.TmdbKind
import com.snaix.pikpak.library.tmdb.normalizeTmdbTitle
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.screenNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class DanmakuTarget(
    val titles: List<String>, val year: Int?, val season: Int?, val episode: Int?,
    val special: Boolean = false,
)

// Only send catalogue titles. A filename, a folder policy or an inferred episode alone is insufficient.
internal fun LibraryPresentation.danmakuTarget(fileId: String): DanmakuTarget? {
    val work = workContaining(fileId) ?: return null
    if (isNsfw(work)) return null
    val match = tmdbMatch(work) ?: return null
    val titles = listOfNotNull(match.title, match.originalTitle).filter { it.isNotBlank() }.distinct()
    if (titles.isEmpty()) return null
    if (match.kind == TmdbKind.Movie) return DanmakuTarget(titles, match.year, null, null)
    val media = work.media.first { it.file.id == fileId }
    val part = media.manual?.part ?: media.parsed.part ?: return null
    val special = part.kind == ScreenKind.Special
    if ((!special && part.kind != ScreenKind.Episode) || part.lastEpisode != null) return null
    return DanmakuTarget(titles, match.year, part.season?.takeIf { it > 0 } ?: 1, part.episode ?: return null, special)
}

private fun titleKey(title: String) = normalizeTmdbTitle(title).lowercase().filter(Char::isLetterOrDigit)
private val seasonSuffix = Regex("""(?i)(?:第\s*([0-9零〇一二两兩三四五六七八九十百]+)\s*[季期]|\b(?:season|s)\s*(\d+)|(\d+)(?:st|nd|rd|th)\s+season)\s*$""")

private fun MatchResult.number() = groupValues.drop(1).firstOrNull(String::isNotEmpty)?.screenNumber()

private fun DanmakuTarget.acceptsType(type: String) = if (season == null) type == "movie"
    else type in setOf("tvseries", "web", "ova", "tv", "other")

internal fun DanmakuTarget.resolve(series: JSONObject): Long? {
    if (!acceptsType(series.optString("type"))) return null
    val names = series.optJSONArray("titles").objects().map { it.optString("title").trim() }
    val keys = titles.map(::titleKey).filter(String::isNotEmpty)
    val mainSeason = names.firstOrNull()?.let { seasonSuffix.find(it) }?.number()
    if (season != null && mainSeason != null && mainSeason != season) return null
    val matches = names.any { name ->
        val suffix = seasonSuffix.find(name).takeIf { season != null }
        val number = suffix?.number() ?: mainSeason
        (number ?: 1) == (season ?: 1) && titleKey(name.take(suffix?.range?.first ?: name.length)) in keys
    }
    if (!matches) return null
    val rows = series.optJSONArray("episodes").objects()
    val episodes = rows.mapNotNull { row ->
        row.optString("episodeNumber").toIntOrNull()?.takeIf { it > 0 }?.let { it to row }
    }.sortedBy { it.first }
    val first = episodes.firstOrNull() ?: return null
    val startYear = first.second.optString("airDate").take(4).toIntOrNull()
    if ((season ?: 1) == 1 && year != null && startYear != null && kotlin.math.abs(startYear - year) > 1) return null
    if (special) {
        return rows.singleOrNull { row ->
            val code = row.optString("episodeNumber")
            code.startsWith("S", ignoreCase = true) && code.drop(1).toIntOrNull() == episode
        }?.optLong("episodeId")?.takeIf { it > 0 }
    }
    // Some separately listed later seasons keep continuous numbering (e.g. 29 is S02E01).
    val number = (episode ?: 1) + if ((season ?: 1) > 1) first.first - 1 else 0
    if (season == null && episodes.size != 1) return null
    return episodes.singleOrNull { it.first == number }?.second?.optLong("episodeId")?.takeIf { it > 0 }
}

internal suspend fun DanDanPlay.autoEpisode(target: DanmakuTarget): Long? {
    val checked = hashSetOf<Long>()
    for (title in target.titles) {
        currentCoroutineContext().ensureActive()
        val candidates = search(title).episodes.distinctBy { it.animeId }
            .filter { it.animeId > 0 && target.acceptsType(it.type) }
            .sortedByDescending { titleKey(it.seriesTitle) == titleKey(title) }
        // Resolve aliases concurrently, with a small bound even for broad or very short titles.
        val ids = coroutineScope {
            candidates.take(4).filter { checked.add(it.animeId) }.map { candidate ->
                async(Dispatchers.IO) {
                    try {
                        target.resolve(series(candidate.animeId))
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (error is DanmakuServiceError && error.status in listOf(401, 403, 429)) throw error
                        null
                    }
                }
            }.awaitAll().filterNotNull().distinct()
        }
        if (ids.size > 1) return null
        ids.singleOrNull()?.let { return it }
    }
    return null
}
