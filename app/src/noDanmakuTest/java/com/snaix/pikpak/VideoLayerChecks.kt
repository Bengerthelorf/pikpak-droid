package com.snaix.pikpak

import android.view.View
import androidx.media3.ui.PlayerView
import org.junit.Assert.assertNull

internal fun loadTestDanmaku(activity: PlaybackActivity): View? {
    assertNull(activity.videoLayer)
    return null
}

@Suppress("UNUSED_PARAMETER")
internal fun assertDanmaku(surface: PlayerView, layer: View?, expectedColor: Int) = assertNull(layer)
