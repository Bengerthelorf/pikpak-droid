package com.snaix.pikpak.library.tmdb

import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import java.time.LocalDate
import java.util.Locale
import org.json.JSONObject

internal enum class TmdbCreditJob { Director, Writer, Creator }

internal data class TmdbPersonCredit(
    val id: Int,
    val name: String,
    val profile: String?,
    val jobs: Set<TmdbCreditJob>,
    val characters: List<String>,
)

internal data class TmdbGallery(val posters: List<String> = emptyList(), val backdrops: List<String> = emptyList()) {
    companion object {
        fun from(json: JSONObject?) = TmdbGallery(tmdbImagePaths(json, "posters"), tmdbImagePaths(json, "backdrops"))
    }
}

internal fun tmdbImagePaths(json: JSONObject?, key: String): List<String> =
    json?.optJSONArray(key)?.objects().orEmpty().asSequence()
        .mapNotNull { tmdbImagePath(it.stringOrNull("file_path")) }.distinct().toList()

internal data class TmdbCertification(val region: String, val value: String)

internal data class TmdbDetails(
    val identity: TmdbIdentity,
    val overview: String?,
    val date: LocalDate?,
    val runtimeMinutes: Int?,
    val genres: List<String>,
    val score: Double?,
    val votes: Int?,
    val originalTitle: String?,
    val originalLanguage: String?,
    val countries: List<String>,
    val studios: List<String>,
    val networks: List<String>,
    val status: String?,
    val certifications: List<TmdbCertification>,
    val credits: List<TmdbPersonCredit>,
    val gallery: TmdbGallery,
) {
    val leadCredits get() = credits.filter { it.jobs.isNotEmpty() }
    val cast get() = credits.filter { it.jobs.isEmpty() }

    companion object {
        fun from(identity: TmdbIdentity, json: JSONObject): TmdbDetails {
            require(identity.id > 0 && json.optInt("id") == identity.id && !json.optBoolean("adult"))
            val movie = identity.kind == TmdbKind.Movie
            val votes = json.optInt("vote_count").takeIf { it > 0 }
            val score = json.optDouble("vote_average").takeIf { votes != null && it in 0.0..10.0 }
            val runtimes = json.optJSONArray("episode_run_time")
            return TmdbDetails(identity, json.tmdbText("overview", 4000),
                json.tmdbDate(if (movie) "release_date" else "first_air_date"),
                (json.optInt("runtime").takeIf { it > 0 } ?: runtimes?.optInt(0)?.takeIf { it > 0 }),
                json.tmdbNames("genres", 6), score, votes,
                json.tmdbText(if (movie) "original_title" else "original_name"),
                json.tmdbText("original_language", 8)?.takeIf { it.matches(Regex("[a-z]{2,3}")) },
                (json.optJSONArray("production_countries")?.objects().orEmpty().mapNotNull { it.tmdbRegion("iso_3166_1") } +
                    json.optJSONArray("origin_country").let { values ->
                        if (values == null) emptyList() else List(values.length().coerceAtMost(8)) { values.optString(it) }
                            .filter(::validTmdbRegion)
                    }).distinct().take(8),
                json.tmdbNames("production_companies", 8), json.tmdbNames("networks", 6), json.tmdbText("status", 64),
                certifications(json, movie), credits(json, movie), TmdbGallery.from(json.optJSONObject("images")))
        }

        private fun certifications(json: JSONObject, movie: Boolean): List<TmdbCertification> {
            val values = json.optJSONObject(if (movie) "release_dates" else "content_ratings")
                ?.optJSONArray("results")?.objects().orEmpty()
            return values.mapNotNull { row ->
                val region = row.tmdbRegion("iso_3166_1") ?: return@mapNotNull null
                val value = if (movie) row.optJSONArray("release_dates")?.objects()?.asSequence()
                    ?.filter { it.tmdbText("certification", 16) != null }
                    ?.minByOrNull { when (it.optInt("type")) { 3 -> 0; 4 -> 1; else -> 2 } }
                    ?.tmdbText("certification", 16) else row.tmdbText("rating", 16)
                value?.let { TmdbCertification(region, it) }
            }.distinctBy(TmdbCertification::region).take(50)
        }

        private fun credits(json: JSONObject, movie: Boolean): List<TmdbPersonCredit> {
            val people = linkedMapOf<Int, TmdbPersonCredit>()
            fun merge(row: JSONObject, jobs: Set<TmdbCreditJob>, characters: List<String>) {
                val id = row.optInt("id").takeIf { it > 0 } ?: return
                val name = row.tmdbText("name") ?: return
                val prior = people[id]
                people[id] = TmdbPersonCredit(id, name, tmdbImagePath(row.stringOrNull("profile_path")) ?: prior?.profile,
                    prior?.jobs.orEmpty() + jobs, (prior?.characters.orEmpty() + characters).distinct().take(8))
            }
            fun job(value: String): TmdbCreditJob? = when (value) {
                "Director", "Series Director" -> TmdbCreditJob.Director
                "Writer", "Screenplay", "Teleplay", "Story", "Staff Writer", "Head Writer" -> TmdbCreditJob.Writer
                else -> null
            }
            if (!movie) json.optJSONArray("created_by")?.objects().orEmpty().take(10)
                .forEach { merge(it, setOf(TmdbCreditJob.Creator), emptyList()) }
            val values = json.optJSONObject(if (movie) "credits" else "aggregate_credits")
            values?.optJSONArray("crew")?.objects().orEmpty().asSequence().mapNotNull { row ->
                val jobs = (listOfNotNull(job(row.optString("job"))) +
                    row.optJSONArray("jobs")?.objects().orEmpty().mapNotNull { job(it.optString("job")) }).toSet()
                jobs.takeIf { it.isNotEmpty() }?.let { row to it }
            }.forEach { (row, jobs) -> merge(row, jobs, emptyList()) }
            values?.optJSONArray("cast")?.objects().orEmpty().asSequence().sortedBy { it.optInt("order", Int.MAX_VALUE) }
                .forEach { row ->
                    val characters = listOfNotNull(row.tmdbText("character")) +
                        row.optJSONArray("roles")?.objects().orEmpty().mapNotNull { it.tmdbText("character") }
                    merge(row, emptySet(), characters)
                }
            return people.values.toList()
        }
    }
}

internal data class TmdbPerson(
    val name: String,
    val profile: String?,
    val biography: String?,
    val profession: String?,
    val birthday: LocalDate?,
    val deathday: LocalDate?,
    val birthplace: String?,
    val knownFor: List<String>,
) {
    companion object {
        fun from(id: Int, json: JSONObject): TmdbPerson {
            require(id > 0 && json.optInt("id") == id && !json.optBoolean("adult"))
            val credits = json.optJSONObject("combined_credits")
            val representative = listOf("cast", "crew").flatMap { credits?.optJSONArray(it)?.objects().orEmpty() }
                .asSequence().filterNot { it.optBoolean("adult") }
                .sortedByDescending { it.optInt("vote_count") }
                .distinctBy { it.optString("media_type") to it.optInt("id") }
                .mapNotNull { row ->
                    val type = row.optString("media_type")
                    val title = when (type) {
                        "movie" -> row.tmdbText("title")
                        "tv" -> row.tmdbText("name")
                        else -> null
                    }
                    val date = row.tmdbDate(if (type == "movie") "release_date" else "first_air_date")
                    title?.let { if (date != null) "$it (${date.year})" else it }
                }.take(10).toList()
            return TmdbPerson(checkNotNull(json.tmdbText("name")), tmdbImagePath(json.stringOrNull("profile_path")),
                json.tmdbText("biography", 12_000), json.tmdbText("known_for_department", 64),
                json.tmdbDate("birthday"), json.tmdbDate("deathday"), json.tmdbText("place_of_birth"), representative)
        }
    }
}

internal data class TmdbArtChoice(val path: String, val type: TmdbArt) {
    fun json() = JSONObject().put("path", path).put("type", type.name)
    fun poster(owner: String, client: TmdbClient) = TmdbPoster(owner, path, client, type)

    companion object {
        fun from(json: JSONObject?): TmdbArtChoice? {
            val path = tmdbImagePath(json?.stringOrNull("path")) ?: return null
            val type = TmdbArt.entries.firstOrNull { it.name == json?.optString("type") } ?: return null
            return TmdbArtChoice(path, type).takeIf { type == TmdbArt.Poster || type == TmdbArt.Backdrop }
        }
    }
}

internal data class TmdbWorkArtwork(val poster: TmdbArtChoice? = null, val hero: TmdbArtChoice? = null) {
    fun json() = JSONObject().put("poster", poster?.json()).put("hero", hero?.json())

    companion object {
        fun from(json: JSONObject) = TmdbWorkArtwork(TmdbArtChoice.from(json.optJSONObject("poster"))
            ?.takeIf { it.type == TmdbArt.Poster }, TmdbArtChoice.from(json.optJSONObject("hero")))
    }
}

private fun JSONObject.tmdbText(key: String, max: Int = 240): String? =
    stringOrNull(key)?.trim()?.take(max)?.takeIf(String::isNotEmpty)

private fun JSONObject.tmdbDate(key: String) =
    tmdbText(key, 10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

private fun JSONObject.tmdbNames(key: String, limit: Int) =
    optJSONArray(key)?.objects().orEmpty().mapNotNull { it.tmdbText("name") }.distinct().take(limit)

private fun JSONObject.tmdbRegion(key: String) = tmdbText(key, 2)?.takeIf(::validTmdbRegion)
private fun validTmdbRegion(region: String) = region.length == 2 && region.all { it in 'A'..'Z' }

internal fun tmdbRegionName(region: String, locale: Locale) =
    Locale.Builder().setRegion(region).build().getDisplayCountry(locale).ifBlank { region }
