package com.snaix.pikpak.player.danmaku

import android.content.Context
import com.snaix.pikpak.drive.preview.digestKey

internal fun danmakuSeasonPrefs(context: Context, owner: String) =
    context.getSharedPreferences("danmaku-season-${digestKey(owner)}", Context.MODE_PRIVATE)

internal fun forgetDanmakuSeasons(context: Context, owner: String) =
    danmakuSeasonPrefs(context, owner).let { synchronized(it) { it.edit().clear().commit() } }
