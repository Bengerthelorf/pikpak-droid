package com.snaix.pikpak

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession

/** One lease for the existing player and MediaSession. The service never creates a player or history writer. */
@OptIn(UnstableApi::class)
internal object BackgroundAudio {
    data class Lease(val session: MediaSession, val active: () -> Boolean, val stop: () -> Unit) {
        val id get() = session.id
    }

    var current: Lease? = null
        private set

    fun start(context: Context, lease: Lease): Boolean {
        if (current != null) return false
        current = lease
        return try {
            ContextCompat.startForegroundService(context, Intent(context, PlaybackAudioService::class.java)
                .setAction(PlaybackAudioService.START).putExtra(PlaybackAudioService.LEASE, lease.id))
            true
        } catch (_: IllegalStateException) {
            current = null
            false
        } catch (_: SecurityException) {
            current = null
            false
        }
    }

    fun release(context: Context, lease: Lease) {
        if (current !== lease) return
        current = null
        context.stopService(Intent(context, PlaybackAudioService::class.java))
    }
}

@OptIn(UnstableApi::class)
class PlaybackAudioService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var lease: BackgroundAudio.Lease? = null
    private val idle = Runnable { lease?.stop?.invoke() }
    private val changes = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) publish()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val active = BackgroundAudio.current
        if (active == null || !active.active()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.getStringExtra(LEASE) != active.id) return START_NOT_STICKY
        if (intent.action == START) {
            lease?.session?.player?.removeListener(changes)
            lease = active
            active.session.player.addListener(changes)
            publish()
        } else if (lease === active) {
            when (intent.action) {
                PLAY -> active.session.player.play()
                PAUSE -> active.session.player.pause()
                STOP -> active.stop()
            }
        }
        return START_NOT_STICKY
    }

    private fun publish() {
        val active = lease ?: return
        if (BackgroundAudio.current !== active || !active.active()) return
        val player = active.session.player
        main.removeCallbacks(idle)
        if (!player.playWhenReady || player.playbackState == Player.STATE_ENDED) main.postDelayed(idle, 5 * 60_000L)
        val manager = getSystemService(NotificationManager::class.java)
        val title = getString(R.string.audio_background)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val running = player.playWhenReady
        val transport = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, if (running) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play),
            getString(if (running) R.string.audio_pause else R.string.audio_play),
            command(active, if (running) PAUSE else PLAY, 1),
        ).build()
        val stop = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.audio_stop), command(active, STOP, 2)).build()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, PlaybackActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_transfer_cloud).setContentTitle(title).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true).setOngoing(running)
            .setDeleteIntent(command(active, STOP, 3)).addAction(transport).addAction(stop)
            .setStyle(Notification.MediaStyle().setMediaSession(active.session.platformToken).setShowActionsInCompactView(0, 1))
            .build()
        try {
            ServiceCompat.startForeground(this, NOTICE, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (_: IllegalStateException) {
            active.stop()
        } catch (_: SecurityException) {
            active.stop()
        }
    }

    private fun command(active: BackgroundAudio.Lease, action: String, id: Int): PendingIntent =
        PendingIntent.getService(this, id, Intent(this, javaClass).setAction(action).putExtra(LEASE, active.id),
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    override fun onTaskRemoved(rootIntent: Intent?) {
        lease?.stop?.invoke()
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(idle)
        val previous = lease
        lease = null
        previous?.session?.player?.removeListener(changes)
        if (BackgroundAudio.current === previous) previous?.stop?.invoke()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        internal const val START = "background_audio.start"
        internal const val LEASE = "background_audio.lease"
        private const val PLAY = "background_audio.play"
        private const val PAUSE = "background_audio.pause"
        private const val STOP = "background_audio.stop"
        private const val CHANNEL = "background_audio"
        private const val NOTICE = 1903
    }
}
