package com.snaix.pikpak.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.TypedValue
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.snaix.pikpak.R
import com.snaix.pikpak.workspace.Page

internal const val APPEARANCE_PREFERENCES = "appearance"
internal const val APPEARANCE_THEME = "theme"
internal const val APPEARANCE_SYSTEM_COLORS = "system_colors"
internal const val APPEARANCE_STARTUP_PAGE = "startup_page"
internal const val LIBRARY_NSFW_IN_WATCHING = "library_nsfw_in_watching"
internal const val LIBRARY_NSFW_EXPANDED_DEFAULT = "library_nsfw_expanded_default"
internal const val PLAYBACK_DEFAULT_QUALITY = "playback_default_quality"
internal const val PLAYBACK_RATE_DISPLAY = "playback_rate_display"
internal enum class RateDisplay(val label: Int) {
    Automatic(R.string.playback_rate_auto), Always(R.string.playback_rate_always), Off(R.string.playback_rate_off);
}

internal fun SharedPreferences.rateDisplay(): RateDisplay {
    val stored = getString(PLAYBACK_RATE_DISPLAY, null)
    return RateDisplay.entries.firstOrNull { it.name == stored } ?: RateDisplay.Automatic
}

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

/** One UI replaces SESL's selector with a literal color, including inside preference dialogs.
 * An activity theme cannot turn off those resource overlays. Check the resources in this context
 * so applying or removing the system palette also takes effect after configuration changes. */
@SuppressLint("PrivateResource")
internal fun Context.hasOneUiPalette(): Boolean {
    if (Build.VERSION.SDK_INT < 31 || !Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return false
    val track = TypedValue()
    resources.getValue(androidx.appcompat.R.color.sesl_switch_track_on_color_light, track, true)
    return track.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT ||
        getColor(androidx.appcompat.R.color.sesl_primary_dark_color_light) !=
            getColor(androidx.appcompat.R.color.sesl_blue_dark_color_light)
}

internal fun Context.appearanceTheme(): Int =
    if (Build.VERSION.SDK_INT >= 31 && !appearancePreferences().getBoolean(APPEARANCE_SYSTEM_COLORS, true) &&
        !hasOneUiPalette()) R.style.AppTheme_Blue else R.style.AppTheme

internal fun AppCompatActivity.applySavedTheme() {
    val mode = appearancePreferences().themeMode()
    if (delegate.localNightMode != mode.nightMode) delegate.localNightMode = mode.nightMode
}
