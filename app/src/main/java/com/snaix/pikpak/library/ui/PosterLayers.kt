package com.snaix.pikpak.library.ui

import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import com.snaix.pikpak.library.metadata.AdultPoster
import com.snaix.pikpak.library.metadata.AdultPosterView
import com.snaix.pikpak.library.tmdb.TmdbPoster
import com.snaix.pikpak.library.tmdb.TmdbPosterView
import com.snaix.pikpak.ui.showWhen
import kotlinx.coroutines.CoroutineScope

/** Adds remote posters over the local placeholder while keeping the card's controls above them. */
internal class PosterLayers private constructor(
    private val container: FrameLayout,
    private val foreground: View,
    private val scope: CoroutineScope,
) {
    private var tmdb: TmdbPosterView? = null
    private var adult: AdultPosterView? = null

    fun clear() = update(null, null)

    private fun update(tmdbPoster: TmdbPoster?, adultPoster: AdultPoster?) {
        if (tmdbPoster != null && tmdb == null) {
            tmdb = TmdbPosterView(container.context, scope).also { insert(it, adult ?: foreground) }
        }
        if (adultPoster != null && adult == null) {
            adult = AdultPosterView(container.context, scope).also { insert(it, foreground) }
        }
        tmdb?.apply {
            showWhen(tmdbPoster != null)
            bind(tmdbPoster)
        }
        adult?.apply {
            showWhen(adultPoster != null)
            bind(adultPoster)
        }
    }

    private fun insert(view: View, before: View) {
        container.addView(view, container.indexOfChild(before), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    companion object {
        fun bind(
            current: PosterLayers?, container: FrameLayout, foreground: View, scope: CoroutineScope,
            tmdb: TmdbPoster?, adult: AdultPoster?,
        ): PosterLayers? {
            if (current == null && tmdb == null && adult == null) return null
            return (current ?: PosterLayers(container, foreground, scope)).also { it.update(tmdb, adult) }
        }
    }
}

/** Hold network work briefly while either the strip or its parent is flinging.
 * A recycled holder cancels this coroutine before it reaches the network. */
internal suspend fun deferFlingArtwork(view: View) {
    var ancestor = view.parent
    while (ancestor != null) {
        if (ancestor is androidx.recyclerview.widget.RecyclerView &&
            ancestor.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_SETTLING) {
            kotlinx.coroutines.delay(100)
            return
        }
        ancestor = ancestor.parent
    }
}
