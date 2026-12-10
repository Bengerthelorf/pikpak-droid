package com.snaix.pikpak.library.cache

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.R
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.notification.ProgressAppearance
import com.snaix.pikpak.notification.cacheProgressNotification
import com.snaix.pikpak.notification.cacheResultNotification
import com.snaix.pikpak.notification.ensureCacheNotificationChannel
import com.snaix.pikpak.settings.AppLanguages
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal object LibraryScanNotification {
    const val ID = 7402
    const val AUTOMATIC_ID = 7404
    private const val CHANNEL = "library_scan"
    private const val START_DELAY_MS = 500L
    private const val UPDATE_INTERVAL_MS = 1_000L

    suspend fun watch(app: DroidApplication, id: Int, progress: Flow<LibraryScanProgress?>) {
        val manager = app.getSystemService(NotificationManager::class.java)
        var displayed: LibraryScanProgress? = null
        var startedAt: Long? = null
        var wasPrivate = false
        var postedAt = 0L
        try {
            val privacy = app.appPrivacy.state.map { it.enabled }.distinctUntilChanged()
            combine(progress, privacy, ::Pair).collectLatest { (next, private) ->
                if (next == null) {
                    startedAt = null
                    if (id == AUTOMATIC_ID && displayed != null) {
                        // Allow the metadata phase to replace the file-scan card in place.
                        delay(START_DELAY_MS)
                        manager.cancel(id)
                    }
                    displayed = null
                    return@collectLatest
                }
                val now = SystemClock.elapsedRealtime()
                val started = startedAt ?: now.also { startedAt = it }
                if (displayed == null) {
                    // Keep the same deadline while frequent inline updates replace each other.
                    delay((START_DELAY_MS - (now - started)).coerceAtLeast(0L))
                } else if (displayed?.phase != next.phase && next.knownTotal != null && next.filesProcessed == 0) {
                    // A fast phase transition often already has results before System UI draws the card.
                    delay(START_DELAY_MS)
                } else if (displayed?.phase == next.phase && (displayed?.knownTotal == null) == (next.knownTotal == null) &&
                    wasPrivate == private) {
                    delay((UPDATE_INTERVAL_MS - (now - postedAt)).coerceAtLeast(0L))
                }
                if (!manager.areNotificationsEnabled()) return@collectLatest
                val promote = Build.VERSION.SDK_INT >= 36 && manager.canPostPromotedNotifications()
                try {
                    manager.notify(id, build(app, next, private, promote, id))
                    displayed = next
                    wasPrivate = private
                    postedAt = SystemClock.elapsedRealtime()
                } catch (_: SecurityException) {
                    // Notification access can change while a scan is running.
                }
            }
        } finally {
            if (id == AUTOMATIC_ID && displayed != null) manager.cancel(id)
        }
    }

    fun result(context: Context, summary: String): Notification =
        context.cacheResultNotification(CHANNEL, ID, ProgressAppearance.Library, R.string.ui_library_cache, summary)

    fun clearResult(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }

    fun build(context: Context, progress: LibraryScanProgress, redact: Boolean, promote: Boolean, id: Int = ID): Notification {
        val resources = context.createConfigurationContext(Configuration().apply {
            setLocale(AppLanguages.locale)
        }).resources
        context.ensureCacheNotificationChannel(CHANNEL, resources.getString(R.string.library_title))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val open = launch?.let {
            PendingIntent.getActivity(context, id, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val done = progress.filesProcessed
        return context.cacheProgressNotification(
            CHANNEL, ProgressAppearance.Library,
            title = resources.getString(progress.phase.title), summary = progress.details(resources),
            done = done, total = progress.knownTotal, shortTitle = resources.getString(R.string.library_scan_short),
            open = open, redact = redact, promote = promote && (done > 0 || progress.phase.isMetadata),
        )
    }
}
