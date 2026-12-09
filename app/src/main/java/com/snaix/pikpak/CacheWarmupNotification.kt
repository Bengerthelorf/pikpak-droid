package com.snaix.pikpak

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal object CacheWarmupNotification {
    const val ID = 7401
    private const val CHANNEL = "cache_warmup"

    fun build(context: Context, state: CacheWarmupState): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channelName = appString(R.string.model_notification_cache_channel)
        val existing = manager.getNotificationChannel(CHANNEL)
        if (existing == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, channelName, NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
            })
        } else if (existing.name.toString() != channelName) {
            existing.name = channelName
            manager.createNotificationChannel(existing)
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(context, ID,
            settingsIntent(context, SettingsSection.Cache).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        if (context.appPrivacy?.state?.value?.enabled == true) {
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_cache_notification)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.privacy_notification))
                .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
        }
        val stop = PendingIntent.getService(context, ID, PreviewWarmupService.cancelIntent(context), flags)
        val total = state.total?.takeIf { it > 0 }
        val done = if (total == null) 0 else state.completed.coerceIn(0, total)
        val builder = Notification.Builder(context, CHANNEL)
            .setContentTitle(appString(R.string.model_notification_caching))
            .setContentText(state.summary.ifBlank { appString(R.string.model_cache_preparing) })
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(Notification.Action.Builder(null, appString(R.string.model_cache_stop), stop).build())
        val chip = if (total == null) appString(R.string.model_cache_short) else "${done * 100L / total}%"
        return builder.buildLiveProgress(context, ProgressAppearance.Cache, done, total, chip)
    }
}
