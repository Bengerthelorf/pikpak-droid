package com.snaix.pikpak.notification

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import com.snaix.pikpak.PreviewWarmupService
import com.snaix.pikpak.R
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.drive.preview.CacheWarmupState
import com.snaix.pikpak.drive.preview.CacheWarmupTarget
import com.snaix.pikpak.settings.appString

internal object CacheWarmupNotification {
    const val ID = 7401
    private const val IMAGES_ID = 7403
    private const val CHANNEL = "cache_warmup"

    fun id(target: CacheWarmupTarget) = if (target == CacheWarmupTarget.Previews) IMAGES_ID else ID

    fun result(context: Context, target: CacheWarmupTarget, summary: String): Notification =
        context.cacheResultNotification(CHANNEL, id(target),
            if (target == CacheWarmupTarget.Previews) ProgressAppearance.Images else ProgressAppearance.Cache,
            if (target == CacheWarmupTarget.Previews) R.string.ui_preview_cache else R.string.ui_directory_cache, summary)

    fun build(context: Context, state: CacheWarmupState): Notification {
        val target = state.target ?: state.stage
        val progressId = id(target)
        val images = target == CacheWarmupTarget.Previews
        val appearance = if (images) ProgressAppearance.Images else ProgressAppearance.Cache
        context.ensureCacheNotificationChannel(CHANNEL, appString(R.string.model_notification_cache_channel))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(context, progressId, PreviewWarmupService.cancelIntent(context), flags)
        return context.cacheProgressNotification(
            CHANNEL, appearance,
            title = appString(if (images) R.string.model_notification_cache_previews else R.string.model_cache_building_directory),
            summary = state.summary.ifBlank { appString(R.string.model_cache_preparing) },
            done = state.completed, total = state.total,
            shortTitle = appString(if (images) R.string.model_cache_images_short else R.string.model_cache_short),
            open = context.cacheSettingsNotificationIntent(progressId),
            redact = context.appPrivacy?.state?.value?.enabled == true,
            action = Notification.Action.Builder(null, appString(R.string.model_cache_stop), stop).build(),
        )
    }
}
