package com.snaix.pikpak.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import com.snaix.pikpak.R
import com.snaix.pikpak.SettingsSection
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.settingsIntent

internal fun Context.ensureCacheNotificationChannel(id: String, name: String) {
    val manager = getSystemService(NotificationManager::class.java)
    val existing = manager.getNotificationChannel(id)
    if (existing == null) {
        manager.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        })
    } else if (existing.name.toString() != name) {
        existing.name = name
        manager.createNotificationChannel(existing)
    }
}

internal fun Context.cacheSettingsNotificationIntent(id: Int): PendingIntent = PendingIntent.getActivity(this, id,
    settingsIntent(this, SettingsSection.Cache).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

internal fun Context.cacheProgressNotification(
    channel: String, appearance: ProgressAppearance, title: String, summary: String,
    done: Int, total: Int?, shortTitle: String, open: PendingIntent?, redact: Boolean,
    promote: Boolean = true, action: Notification.Action? = null,
): Notification {
    fun builder(label: String, text: String) = Notification.Builder(this, channel)
        .setSmallIcon(appearance.icon).setContentTitle(label).setContentText(text).setContentIntent(open)
        .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
        .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)

    val generic = builder(appString(R.string.app_name), appString(R.string.privacy_notification)).build()
    if (redact) return generic
    val notification = builder(title, summary).setPublicVersion(generic)
    action?.let(notification::addAction)
    val count = total?.takeIf { it > 0 }
    val completed = count?.let { done.coerceIn(0, it) } ?: 0
    val chip = progressPercent(completed, count)?.takeIf { it > 0 }?.let { "$it%" } ?: shortTitle
    return notification.buildLiveProgress(this, appearance, completed, count, chip, promote)
}

internal fun Context.cacheResultNotification(
    channel: String, id: Int, appearance: ProgressAppearance, title: Int, summary: String,
): Notification {
    val open = cacheSettingsNotificationIntent(id)
    fun build(label: String, text: String, public: Notification? = null) = Notification.Builder(this, channel)
        .setSmallIcon(appearance.icon).setColor(getColor(appearance.color))
        .setContentTitle(label).setContentText(text).setContentIntent(open)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setCategory(Notification.CATEGORY_STATUS).setVisibility(Notification.VISIBILITY_PRIVATE)
        .setPublicVersion(public).setAutoCancel(true).setOnlyAlertOnce(true).build()

    val generic = build(appString(R.string.app_name), appString(R.string.privacy_notification))
    return if (appPrivacy?.state?.value?.enabled == true) generic else build(appString(title), summary, generic)
}

/** Replace the existing Live Update with its result, releasing the foreground-service slot. */
internal fun Service.finishCacheForeground(id: Int, notification: Notification?) {
    val manager = getSystemService(NotificationManager::class.java)
    if (notification == null || !manager.areNotificationsEnabled()) {
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        return
    }
    stopForeground(Service.STOP_FOREGROUND_DETACH)
    try {
        manager.notify(id, notification)
    } catch (_: SecurityException) {
        manager.cancel(id)
    }
}
