package com.snaix.pikpak.player

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.media3.ui.PlayerView

internal interface VideoLayerState

internal interface VideoLayer {
    val view: View
    fun foreground(active: Boolean) = Unit
    fun drawingRate(): Int? = null
    fun changeMedia(title: String, fileId: String)
    fun openDocument(uri: android.net.Uri)
    fun reserveCaptions(top: Int, bottom: Int) = Unit
    fun attachTo(surface: PlayerView?)
    fun createControl(parent: ViewGroup): View
    fun restore(saved: Bundle?, retained: VideoLayerState?)
    fun save(out: Bundle)
    fun snapshot(): VideoLayerState
}
