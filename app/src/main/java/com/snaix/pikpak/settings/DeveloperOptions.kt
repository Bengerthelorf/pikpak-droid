package com.snaix.pikpak.settings

import android.content.Context

internal object DeveloperOptions {
    const val ENABLED = "developer_options_enabled"
    const val SOURCE_INFO = "developer_video_source_info"
    const val PLAYBACK_STATS = "developer_video_playback_stats"
    const val UNLOCK_TAPS = 7
    const val TAP_TIMEOUT_MS = 1_200L

    fun isEnabled(context: Context) = context.appearancePreferences().getBoolean(ENABLED, false)
}
