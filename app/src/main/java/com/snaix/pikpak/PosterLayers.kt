package com.snaix.pikpak

import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope

/** Adds remote posters over the local placeholder while keeping the card's controls above them. */
internal class PosterLayers private constructor(
    private val container: FrameLayout,
    private val foreground: View,
    private val scope: CoroutineScope,
) {
    private var tmdb: TmdbPosterView? = null
    private var metaTube: MetaTubePosterView? = null

    fun clear() = update(null, null)

    private fun update(tmdbPoster: TmdbPoster?, metaTubePoster: MetaTubePoster?) {
        if (tmdbPoster != null && tmdb == null) {
            tmdb = TmdbPosterView(container.context, scope).also { insert(it, metaTube ?: foreground) }
        }
        if (metaTubePoster != null && metaTube == null) {
            metaTube = MetaTubePosterView(container.context, scope).also { insert(it, foreground) }
        }
        tmdb?.apply {
            showWhen(tmdbPoster != null)
            bind(tmdbPoster)
        }
        metaTube?.apply {
            showWhen(metaTubePoster != null)
            bind(metaTubePoster)
        }
    }

    private fun insert(view: View, before: View) {
        container.addView(view, container.indexOfChild(before), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    companion object {
        fun bind(
            current: PosterLayers?, container: FrameLayout, foreground: View, scope: CoroutineScope,
            tmdb: TmdbPoster?, metaTube: MetaTubePoster?,
        ): PosterLayers? {
            if (current == null && tmdb == null && metaTube == null) return null
            return (current ?: PosterLayers(container, foreground, scope)).also { it.update(tmdb, metaTube) }
        }
    }
}
