package com.snaix.pikpak.player.danmaku

import androidx.media3.ui.PlayerView
import androidx.preference.PreferenceScreen
import com.snaix.pikpak.PlaybackActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.player.VideoLayer

internal val playbackSettingsSummary get() = R.string.video_processing_title

@Suppress("UNUSED_PARAMETER")
internal fun addDanmakuSettings(screen: PreferenceScreen) = Unit

@Suppress("UNUSED_PARAMETER")
internal fun createVideoLayer(
    activity: PlaybackActivity, surface: PlayerView, title: String, fileId: String,
    owner: String?, offline: Boolean, leavingPlayer: (Boolean) -> Unit,
): VideoLayer? = null

internal fun forgetDanmakuSeasons(context: android.content.Context, owner: String) =
    context.deleteSharedPreferences("danmaku-season-${digestKey(owner)}")
