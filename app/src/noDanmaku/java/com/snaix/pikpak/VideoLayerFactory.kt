package com.snaix.pikpak

import androidx.media3.ui.PlayerView
import androidx.preference.PreferenceScreen

@Suppress("UNUSED_PARAMETER")
internal fun addDanmakuSettings(screen: PreferenceScreen) = Unit

@Suppress("UNUSED_PARAMETER")
internal fun createVideoLayer(
    activity: PlaybackActivity, surface: PlayerView, title: String, fileId: String,
    owner: String?, leavingPlayer: (Boolean) -> Unit,
): VideoLayer? = null
