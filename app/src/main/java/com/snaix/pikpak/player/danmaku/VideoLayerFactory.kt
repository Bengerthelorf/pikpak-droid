package com.snaix.pikpak.player.danmaku

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.media3.ui.PlayerView
import com.snaix.pikpak.PlaybackActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.player.VideoLayer
import com.snaix.pikpak.player.VideoLayerState

private data class LoadedComments(val items: List<DanmakuComment>) : VideoLayerState

internal fun createVideoLayer(
    activity: PlaybackActivity, surface: PlayerView, title: String, fileId: String,
    owner: String?, offline: Boolean, pickDocument: () -> Unit,
): VideoLayer {
    val overlay = DanmakuOverlay(surface.context, activity.miniPlayer)
    overlay.attachTo(surface)
    lateinit var controller: PlaybackDanmaku
    var pickerGeneration = 0L
    controller = PlaybackDanmaku(activity, overlay, title, fileId, owner, offline = offline) {
        pickerGeneration = controller.generation
        pickDocument()
    }
    return object : VideoLayer {
        override val view = overlay
        override fun openDocument(uri: android.net.Uri) {
            if (pickerGeneration == controller.generation) controller.openXml(uri)
        }
        override fun foreground(active: Boolean) = overlay.foreground(active)
        override fun drawingRate() = overlay.drawingRate()
        override fun changeMedia(title: String, fileId: String) = controller.changeMedia(title, fileId)
        override fun reserveCaptions(top: Int, bottom: Int) = overlay.captionSpace(top, bottom)
        override fun attachTo(surface: PlayerView?) = overlay.attachTo(surface)
        override fun createControl(parent: ViewGroup) = LayoutInflater.from(parent.context)
            .inflate(R.layout.playback_danmaku_control, parent, false).apply {
                setOnClickListener { controller.menu() }
            }
        override fun restore(saved: Bundle?, retained: VideoLayerState?) =
            controller.restore(saved, (retained as? LoadedComments)?.items.orEmpty())
        override fun save(out: Bundle) = controller.save(out)
        override fun snapshot() = LoadedComments(overlay.comments)
    }
}
