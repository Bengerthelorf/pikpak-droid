package com.snaix.pikpak.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.snaix.pikpak.R
import com.snaix.pikpak.workspace.Page

internal const val APPEARANCE_PREFERENCES = "appearance"
internal const val APPEARANCE_THEME = "theme"
internal const val APPEARANCE_STARTUP_PAGE = "startup_page"
internal const val LIBRARY_NSFW_IN_WATCHING = "library_nsfw_in_watching"
internal const val LIBRARY_NSFW_EXPANDED_DEFAULT = "library_nsfw_expanded_default"
internal const val APPEARANCE_THUMBNAILS = "thumbnails"
internal const val DRIVE_FOLDER_STATS = "folder_stats"
internal const val APPEARANCE_PREVIEW_CACHE = "preview_cache"

internal enum class ThemeMode(private val titleResource: Int, val nightMode: Int) {
    System(R.string.model_theme_system, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    Light(R.string.model_theme_light, AppCompatDelegate.MODE_NIGHT_NO),
    Dark(R.string.model_theme_dark, AppCompatDelegate.MODE_NIGHT_YES);

    val label: String get() = appString(titleResource)
}

internal fun Context.appearancePreferences(): SharedPreferences =
    getSharedPreferences(APPEARANCE_PREFERENCES, Context.MODE_PRIVATE)

internal fun SharedPreferences.startupPage(): Page =
    if (getString(APPEARANCE_STARTUP_PAGE, null) == Page.Library.name) Page.Library else Page.Files

internal fun SharedPreferences.themeMode(): ThemeMode {
    val saved = getString(APPEARANCE_THEME, null)
    return ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.System
}

internal fun AppCompatActivity.applySavedTheme() {
    val mode = appearancePreferences().themeMode()
    if (delegate.localNightMode != mode.nightMode) delegate.localNightMode = mode.nightMode
}
