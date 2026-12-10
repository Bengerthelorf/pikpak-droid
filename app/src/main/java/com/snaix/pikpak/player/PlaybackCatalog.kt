package com.snaix.pikpak.player

import android.content.Context
import com.snaix.pikpak.library.LibraryAccount
import com.snaix.pikpak.library.LibraryPresentation
import com.snaix.pikpak.library.ScreenBinding
import com.snaix.pikpak.library.ScreenBindings
import com.snaix.pikpak.library.cache.LibraryDatabase
import com.snaix.pikpak.library.metatube.MetaTubeMatchStore
import com.snaix.pikpak.library.theporndb.ThePornDbMatchStore
import com.snaix.pikpak.library.tmdb.TmdbCatalog
import com.snaix.pikpak.library.tmdb.TmdbLibraryCache
import com.snaix.pikpak.settings.tmdbMetadataLanguage

internal data class PlaybackCatalog(
    val bindings: Map<String, ScreenBinding>,
    val tmdb: TmdbLibraryCache?,
    val library: LibraryPresentation,
)

internal fun Context.readPlaybackCatalog(owner: String, saved: LibraryAccount?, candidateIds: Set<String>): PlaybackCatalog {
    val bindings = runCatching { ScreenBindings(this).read(owner) }.getOrDefault(emptyMap())
    val tmdb = TmdbCatalog(this)
    val matches = if (tmdb.hasToken()) {
        runCatching { tmdb.library(owner, tmdbMetadataLanguage(this)) }.getOrNull()
    } else null
    val works = saved?.let { account ->
        LibraryDatabase.get(this).grouping.resolve(owner, account, bindings, matches?.links.orEmpty())
    }.orEmpty()
    val relevantIds = candidateIds + works.asSequence().filter { work -> work.media.any { it.file.id in candidateIds } }
        .flatMap { it.media.asSequence() }.map { it.file.id }
    val metaTubeNsfw = MetaTubeMatchStore(this).nsfwBindings(owner, relevantIds.asSequence())
    val thePornDbNsfw = ThePornDbMatchStore(this).read(owner, relevantIds.asSequence(), includeMetadata = false).nsfwBindings
    val presentation = LibraryPresentation(
        owner, saved?.sources.orEmpty(), works, saved?.annotations.orEmpty(), emptyMap(), incomplete = false,
        tmdb = matches?.works.orEmpty(), tmdbLinks = matches?.links.orEmpty(), tmdbArtwork = matches?.artwork.orEmpty(),
        tmdbManualFiles = matches?.manualFiles.orEmpty(), nsfwBindings = metaTubeNsfw, thePornDbNsfwBindings = thePornDbNsfw,
    )
    return PlaybackCatalog(bindings, matches, presentation)
}
