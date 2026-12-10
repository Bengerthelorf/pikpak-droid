package com.snaix.pikpak.library.ui

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.PlayerView
import com.snaix.pikpak.player.PlaybackSource
import com.snaix.pikpak.R
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.httpsUri
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.message
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.player.PlaybackHttpSource
import com.snaix.pikpak.player.PlaybackReadScope
import com.snaix.pikpak.ui.dialogForm
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.Page
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val LIBRARY_CLIP_DURATION_MS = 12_000L
private const val CLIP_DEADLINE_MS = 20_000L

internal class LibraryClipLimitReached : IOException("Preview limit reached")

/** One decoder loads one progressive source at a time. Redirects and ignored Range prefixes count. */
internal class LibraryClipBudget(private var remaining: Long = 8L * 1024 * 1024, private var requests: Int = 5) {
    fun request() {
        if (requests <= 0 || remaining <= 0) throw LibraryClipLimitReached()
        requests--
    }

    fun limit(length: Int): Int {
        if (remaining <= 0) throw LibraryClipLimitReached()
        return minOf(remaining, length.toLong()).toInt()
    }

    fun read(bytes: Int) {
        remaining -= bytes
    }
}

@OptIn(UnstableApi::class)
internal fun libraryClipSource(response: JSONObject): Uri? {
    val progressive = PlaybackSource.from(response).filter { Util.inferContentType(it.uri) == C.CONTENT_TYPE_OTHER }
    val leaner = progressive.filter { it.isOriginal != true && it.height?.let { height -> height <= 720 } == true }
        .minByOrNull { it.height ?: Int.MAX_VALUE }
    val original = httpsUri(response.stringOrNull("download"))?.takeIf { Util.inferContentType(it) == C.CONTENT_TYPE_OTHER }
    return leaner?.uri ?: progressive.firstOrNull()?.uri ?: original
}

@OptIn(UnstableApi::class)
internal class LibraryClipPlayer(
    context: Context,
    view: PlayerView,
    uri: Uri,
    listener: Player.Listener,
) {
    private val reads = PlaybackReadScope()
    @Volatile private var closed = false
    private val player = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
        .setLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(2_000, 5_000, 600, 1_000)
            .setTargetBufferBytes(4 * 1024 * 1024)
            .build())
        .build()
    private val surface = view

    init {
        val budget = LibraryClipBudget()
        val upstream = DefaultDataSource.Factory(context, DataSource.Factory { PlaybackHttpSource(reads, budget) { !closed } })
        val source = ProgressiveMediaSource.Factory(upstream)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0)).createMediaSource(MediaItem.fromUri(uri))
        player.volume = 0f
        player.addListener(listener)
        surface.useController = false
        surface.player = player
        player.setMediaSource(ClippingMediaSource.Builder(source).setEndPositionMs(LIBRARY_CLIP_DURATION_MS).build())
        player.playWhenReady = true
        player.prepare()
    }

    fun close() {
        if (closed) return
        closed = true
        reads.cancel()
        surface.player = null
        player.release()
    }
}

@OptIn(UnstableApi::class)
internal fun libraryClipDialog(
    activity: AppCompatActivity,
    model: CloudModel,
    access: PlaybackAccess,
    file: CloudFile,
    playFull: () -> Unit,
): AlertDialog {
    val privacy = activity.appPrivacy
    val epoch = privacy?.accessEpoch
    fun allowed() = model.playbackAccess() == access && model.page == Page.Library &&
        privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    var player: LibraryClipPlayer? = null
    var load: Job? = null
    var timer: Job? = null
    var boundary: Job? = null
    var security: Job? = null
    val preview = PlayerView(activity).apply {
        contentDescription = activity.getString(R.string.library_clip)
        useController = false
    }
    val status = activity.label(activity.getString(R.string.library_clip_loading), 14f, secondary = true)
    val form = activity.dialogForm(listOf(preview, status))
    preview.updateLayoutParams<ViewGroup.LayoutParams> { height = activity.dp(185) }
    fun stop() {
        load?.cancel()
        timer?.cancel()
        player?.close()
        player = null
    }
    fun message(text: Int) {
        stop()
        status.setText(text)
    }
    val dialog = AlertDialog.Builder(activity).setTitle(file.name).setView(form)
        .setNegativeButton(R.string.ui_close, null)
        .setPositiveButton(R.string.library_clip_full) { _, _ ->
            stop()
            if (allowed()) playFull()
        }.create()
    val observer = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { dialog.dismiss() }
    }
    dialog.setOnShowListener {
        activity.lifecycle.addObserver(observer)
        boundary = activity.lifecycleScope.launch {
            model.observe { model.playbackAccess() to model.page }.collect {
                if (!allowed()) dialog.dismiss()
            }
        }
        security = activity.lifecycleScope.launch {
            privacy?.state?.collect { if (!allowed()) dialog.dismiss() }
        }
        timer = activity.lifecycleScope.launch {
            delay(CLIP_DEADLINE_MS)
            if (dialog.isShowing) message(R.string.library_clip_limit)
        }
        load = activity.lifecycleScope.launch {
            try {
                val source = model.readLibraryClip(access, file.id)
                if (!dialog.isShowing || !allowed()) return@launch
                if (source == null) {
                    message(R.string.library_clip_unavailable)
                    return@launch
                }
                player = LibraryClipPlayer(activity, preview, source, object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (dialog.isShowing && allowed()) status.setText(R.string.library_clip_playing)
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) preview.post {
                            if (dialog.isShowing) message(R.string.library_clip_finished)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val limit = generateSequence<Throwable>(error) { it.cause }.any { it is LibraryClipLimitReached }
                        preview.post {
                            if (dialog.isShowing) message(if (limit) R.string.library_clip_limit else R.string.library_clip_unavailable)
                        }
                    }
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (dialog.isShowing && allowed()) message(R.string.library_clip_unavailable)
            }
        }
    }
    dialog.setOnDismissListener {
        stop()
        activity.lifecycle.removeObserver(observer)
        boundary?.cancel()
        security?.cancel()
    }
    return dialog
}
