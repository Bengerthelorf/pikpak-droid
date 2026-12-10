package com.snaix.pikpak.update

private val stableReleaseVersion = Regex("""v?(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")

internal fun stableReleaseVersionParts(version: String): List<String>? =
    stableReleaseVersion.matchEntire(version)?.groupValues?.drop(1)

internal fun isNewerRelease(candidate: List<String>, installed: List<String>): Boolean {
    for (index in candidate.indices) {
        val length = candidate[index].length.compareTo(installed[index].length)
        val comparison = if (length != 0) length else candidate[index].compareTo(installed[index])
        if (comparison != 0) return comparison > 0
    }
    return false
}
