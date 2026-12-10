package com.snaix.pikpak.library.cache

import android.os.SystemClock

/** Matching counts video files. Enrichment counts requests and can discover more work. */
internal class MatchingProgress(
    private val files: Int,
    private val publish: (LibraryScanProgress) -> Unit,
) {
    private var checkedFiles = 0
    private var matchedWorks = 0
    private var checkedDetails = 0
    private var totalDetails = 0
    private var lastUpdate = 0L

    fun checked(fileCount: Int, matched: Boolean) {
        checkedFiles += fileCount
        if (matched) matchedWorks++
    }

    fun publishMatches(immediate: Boolean = true) =
        report(LibraryScanPhase.Metadata, checkedFiles, files, immediate)

    fun publishDetails(total: Int = totalDetails) {
        totalDetails = total
        report(LibraryScanPhase.Details, checkedDetails, total, immediate = true)
    }

    fun detailChecked() {
        checkedDetails++
        report(LibraryScanPhase.Details, checkedDetails, totalDetails, immediate = false)
    }

    private fun report(phase: LibraryScanPhase, checked: Int, total: Int, immediate: Boolean) {
        if (total == 0) return
        val now = SystemClock.elapsedRealtime()
        if (!immediate && now - lastUpdate < 120L) return
        lastUpdate = now
        publish(LibraryScanProgress(checked, total, matchedWorks, phase))
    }
}
