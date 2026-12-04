package com.snaix.pikpak

import android.content.ActivityNotFoundException
import android.os.Bundle
import android.view.Menu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.ui.PlayerView

private data class LoadedComments(val items: List<DanmakuComment>) : VideoLayerState

internal fun createVideoLayer(
    activity: PlaybackActivity, surface: PlayerView, title: String, fileId: String,
    owner: String?, leavingPlayer: (Boolean) -> Unit,
): VideoLayer? {
    val overlay = DanmakuOverlay(surface.context, activity.miniPlayer)
    overlay.attachTo(surface)
    lateinit var controller: PlaybackDanmaku
    val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) controller.openXml(uri)
    }
    controller = PlaybackDanmaku(activity, overlay, title, fileId, owner) {
        leavingPlayer(true)
        try {
            picker.launch(arrayOf("text/xml", "application/xml", "application/octet-stream"))
        } catch (_: ActivityNotFoundException) {
            leavingPlayer(false)
            Toast.makeText(activity, R.string.danmaku_failed, Toast.LENGTH_SHORT).show()
        }
    }
    return object : VideoLayer {
        override val view = overlay
        override fun attachTo(surface: PlayerView?) = overlay.attachTo(surface)
        override fun addMenu(menu: Menu) {
            menu.add(R.string.danmaku_title).setOnMenuItemClickListener { controller.menu(); true }
        }
        override fun restore(saved: Bundle?, retained: VideoLayerState?) =
            controller.restore(saved, (retained as? LoadedComments)?.items.orEmpty())
        override fun save(out: Bundle) = controller.save(out)
        override fun snapshot() = LoadedComments(overlay.comments)
    }
}
