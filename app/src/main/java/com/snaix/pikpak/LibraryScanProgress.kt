package com.snaix.pikpak

import android.content.Context
import android.content.res.Resources
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout

internal enum class LibraryScanPhase(val title: Int) {
    Files(R.string.library_scan_files), Metadata(R.string.library_scan_metadata),
}

internal data class LibraryScanProgress(
    val filesProcessed: Int,
    val totalFiles: Int? = null,
    val resultsFound: Int = 0,
    val phase: LibraryScanPhase = LibraryScanPhase.Files,
) {
    val knownTotal: Int? get() = totalFiles?.takeIf { it >= filesProcessed }

    fun details(resources: Resources): String {
        val metadata = phase == LibraryScanPhase.Metadata
        val total = knownTotal
        val checked = if (total == null) {
            resources.getQuantityString(
                if (metadata) R.plurals.library_scan_metadata_files_checked else R.plurals.library_scan_files_checked,
                filesProcessed, filesProcessed,
            )
        } else {
            resources.getQuantityString(
                if (metadata) R.plurals.library_scan_metadata_files_total else R.plurals.library_scan_files_total,
                total, filesProcessed, total,
            )
        }
        val result = resources.getQuantityString(
            if (metadata) R.plurals.library_scan_titles_matched else R.plurals.library_scan_videos_found,
            resultsFound, resultsFound,
        )
        return resources.getString(R.string.library_scan_detail, checked, result)
    }
}

/** Companion to the SESL progress track that leaves the listing's bounds alone. */
internal class LibraryScanStatusView(context: Context) : LinearLayout(context) {
    private val title = context.label(size = 14f).apply { setTypeface(null, Typeface.BOLD) }
    private val stats = context.label(size = 13f, secondary = true)

    init {
        orientation = VERTICAL
        background = context.themedCardBackground()
        setPaddingRelative(context.dp(20), context.dp(7), context.dp(20), context.dp(8))
        addFullWidth(title)
        addFullWidth(stats)
        visibility = View.GONE
    }

    fun bind(progress: LibraryScanProgress?) {
        showWhen(progress != null)
        if (progress == null) return
        val heading = context.getString(progress.phase.title)
        if (title.text != heading) title.text = heading
        val details = progress.details(context.resources)
        if (stats.text != details) stats.text = details
    }
}
