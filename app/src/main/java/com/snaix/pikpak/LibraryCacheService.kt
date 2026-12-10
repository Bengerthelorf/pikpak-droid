package com.snaix.pikpak

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.snaix.pikpak.account.AccountSessions
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.library.cache.LibraryScanNotification
import com.snaix.pikpak.library.cache.LibraryScanProgress
import com.snaix.pikpak.notification.finishCacheForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class LibraryCacheService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running: Job? = null
    private var latestStartId = 0
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (running != null) return START_NOT_STICKY

        val app = application as DroidApplication
        val model = app.cloudModel
        val request = model.currentLibraryCacheRequest(intent?.getStringExtra(REQUEST_ID))
        val privacy = app.appPrivacy.state.value
        val status = model.libraryCacheStatus.value
        val manager = getSystemService(NotificationManager::class.java)
        val promote = request != null && Build.VERSION.SDK_INT >= 36 && manager.canPostPromotedNotifications()
        try {
            // Even an invalidated start must satisfy the OS foreground-service deadline.
            val progress = status.progress?.takeIf { request != null } ?: LibraryScanProgress(0)
            startForeground(LibraryScanNotification.ID,
                LibraryScanNotification.build(this, progress, redact = request == null || privacy.enabled, promote = promote))
            foreground = this
        } catch (_: RuntimeException) {
            if (request != null) model.finishLibraryCache(request)
            if (stopSelfResult(startId)) removeForeground()
            return START_NOT_STICKY
        }
        if (request == null) {
            // A newer start may already be queued. Leave its state and foreground slot intact.
            if (stopSelfResult(startId)) removeForeground()
            return START_NOT_STICKY
        }

        val job = scope.launch(AccountSessions.bind(request.stamp), start = CoroutineStart.LAZY) {
            val progress = launch {
                LibraryScanNotification.watch(app, LibraryScanNotification.ID, model.libraryCacheStatus.map { it.progress })
            }
            try {
                model.runLibraryCacheUpdate(request)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                model.finishLibraryCache(request)
            } finally {
                progress.cancel()
                running = null
                if (!destroyed) {
                    val status = model.libraryCacheStatus.value
                    val result = status.message.takeIf { !status.running && model.isCurrentAccount(request.stamp) }
                    finishService(result)
                }
            }
        }
        running = job
        job.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        running?.cancel()
        finishService()
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        removeForeground()
        super.onDestroy()
    }

    private fun finishService(result: String? = null) {
        removeForeground(result)
        stopSelfResult(latestStartId)
    }

    private fun removeForeground(result: String? = null) {
        if (foreground !== this) return
        foreground = null
        finishCacheForeground(LibraryScanNotification.ID, result?.let { LibraryScanNotification.result(this, it) })
    }

    companion object {
        private const val REQUEST_ID = "request_id"
        private var foreground: LibraryCacheService? = null

        internal fun start(context: Context, requestId: String) {
            val request = Intent(context, LibraryCacheService::class.java)
                .putExtra(REQUEST_ID, requestId)
            ContextCompat.startForegroundService(context, request)
        }

        internal fun stop(context: Context): Boolean {
            // A queued start will see the cleared model state and stop after becoming foreground.
            if (foreground == null) return false
            return context.stopService(Intent(context, LibraryCacheService::class.java))
        }
    }
}
