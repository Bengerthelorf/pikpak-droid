package com.snaix.pikpak

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal object LibraryScanNotification {
    const val ID = 7402
    private const val CHANNEL = "library_scan"

    suspend fun watch(app: DroidApplication, progress: Flow<LibraryScanProgress?>) {
        // Short refreshes already have inline progress.
        delay(500)
        val manager = app.getSystemService(NotificationManager::class.java)
        var displayed: LibraryScanProgress? = null
        var wasPrivate = false
        var postedAt = 0L
        try {
            val privacy = app.appPrivacy.state.map { it.enabled }.distinctUntilChanged()
            combine(progress, privacy, ::Pair).collectLatest { (next, private) ->
                if (next == null) {
                    // The file scan clears its inline progress while the model loads metadata.
                    // Keep that card until matching starts or the owning refresh ends.
                    if (displayed?.phase == LibraryScanPhase.Files) return@collectLatest
                    delay(500)
                    if (displayed != null) manager.cancel(ID)
                    displayed = null
                    return@collectLatest
                }
                val now = SystemClock.elapsedRealtime()
                if (displayed?.phase == next.phase && wasPrivate == private && now - postedAt < 1_000) return@collectLatest
                if (!manager.areNotificationsEnabled()) return@collectLatest
                val promote = Build.VERSION.SDK_INT >= 36 && manager.canPostPromotedNotifications()
                try {
                    manager.notify(ID, build(app, next, private, promote))
                    displayed = next
                    wasPrivate = private
                    postedAt = now
                } catch (_: SecurityException) {
                    // Notification access can change while a scan is running.
                }
            }
        } finally {
            if (displayed != null) manager.cancel(ID)
        }
    }

    fun build(context: Context, progress: LibraryScanProgress, redact: Boolean, promote: Boolean): Notification {
        val resources = context.createConfigurationContext(Configuration().apply {
            setLocale(AppLanguages.locale)
        }).resources
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, resources.getString(R.string.library_title),
            NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
            })
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val open = launch?.let {
            PendingIntent.getActivity(context, ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val generic = Notification.Builder(context, CHANNEL)
            .setSmallIcon(ProgressAppearance.Library.icon)
            .setContentTitle(resources.getString(R.string.app_name))
            .setContentText(resources.getString(R.string.privacy_notification))
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .build()
        if (redact) return generic

        val total = progress.knownTotal?.takeIf { it > 0 }
        val done = progress.filesProcessed
        val chip = if (total == null) resources.getString(R.string.library_scan_short) else "${done * 100L / total}%"
        return Notification.Builder(context, CHANNEL)
            .setContentTitle(resources.getString(progress.phase.title))
            .setContentText(progress.details(resources))
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(generic)
            .buildLiveProgress(context, ProgressAppearance.Library, done, total, chip, promote)
    }
}
