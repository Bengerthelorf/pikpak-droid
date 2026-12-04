package com.snaix.pikpak

import android.os.Bundle
import android.view.Menu
import android.view.View
import androidx.media3.ui.PlayerView

internal interface VideoLayerState

internal interface VideoLayer {
    val view: View
    fun attachTo(surface: PlayerView?)
    fun addMenu(menu: Menu)
    fun restore(saved: Bundle?, retained: VideoLayerState?)
    fun save(out: Bundle)
    fun snapshot(): VideoLayerState
}
