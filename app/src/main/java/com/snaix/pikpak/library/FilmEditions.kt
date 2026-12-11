package com.snaix.pikpak.library

import com.snaix.pikpak.library.metadata.LibraryMetadataPolicy
import com.snaix.pikpak.library.metadata.LibraryMetadataProvider
import com.snaix.pikpak.library.metatube.metaTubeNumberInFilename
import com.snaix.pikpak.library.tmdb.TmdbIdentity
import com.snaix.pikpak.library.tmdb.TmdbKind
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.ScreenPart

private val disc = Regex("""(?i)(?:^|[^\p{L}\d])(?:part|pt|cd|disc|disk)[ ._-]*0*(\d{1,3})(?!\d)""")
private val chinesePart = Regex("""第\s*(\d{1,3})\s*[部段碟]""")

internal fun filmNumber(name: String) = metaTubeNumberInFilename(name)?.replace("FC2-PPV-", "FC2-")

private fun ScreenMedia.filmPart(): ScreenMedia {
    if (manual != null) return this
    val stem = file.name.substringBeforeLast('.')
    val number = (disc.findAll(stem).lastOrNull() ?: chinesePart.find(stem))
        ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        ?: parsed.part?.takeIf { it.kind == ScreenKind.Film }?.episode
    return copy(parsed = parsed.copy(part = ScreenPart(ScreenKind.Film, episode = number)))
}

// Keep files and watch positions separate. Only the work displayed on the shelf is shared.
internal fun List<LibraryWork>.mergeFilmEditions(links: Map<String, TmdbIdentity>): List<LibraryWork> {
    val groups = groupBy { work ->
        if (work.media.any { it.manual != null }) return@groupBy null
        val identities = work.media.mapNotNull { links[it.file.id] }.distinct()
        val movie = identities.singleOrNull()?.takeIf { it.kind == TmdbKind.Movie }
        val policy = work.metadata
        val key = when {
            movie != null && policy.allows(LibraryMetadataProvider.Tmdb) -> "tmdb/" + movie.key
            identities.isNotEmpty() -> null
            policy.hasCatalogueSource && work.metaTubeEligible && work.media.all { filmNumber(it.file.name) != null } ->
                work.detectedNumber?.let { "catalog/$it" }
            else -> null
        }
        key?.let { it to policy }
    }
    return groups.flatMap { (key, editions) ->
        if (key == null || editions.singleOrNull()?.media?.size == 1) editions else {
            val files = editions.flatMap { it.media }.map { it.filmPart() }
                .sortedWith(compareBy({ it.parsed.part?.episode ?: 0 }, { it.file.name }, { it.file.id }))
            listOf(editions.first().copy(category = LibraryCategory.Films, media = files))
        }
    }
}

private val LibraryMetadataPolicy.hasCatalogueSource get() =
    LibraryMetadataProvider.MetaTube.id in effectiveSourceIds || LibraryMetadataProvider.ThePornDb.id in effectiveSourceIds
