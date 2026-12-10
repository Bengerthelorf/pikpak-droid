package com.snaix.pikpak.notification

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import com.snaix.pikpak.R

internal enum class ProgressAppearance(val icon: Int, val color: Int, val tracker: Int? = null) {
    Download(R.drawable.ic_transfer_download, R.color.progress_download, R.drawable.tracker_download),
    Upload(R.drawable.ic_transfer_upload, R.color.progress_upload, R.drawable.tracker_upload),
    Cloud(R.drawable.ic_transfer_cloud, R.color.progress_cloud, R.drawable.tracker_cloud),
    Cache(R.drawable.ic_cache_notification, R.color.progress_cache),
    Images(R.drawable.ic_image_cache_notification, R.color.progress_upload),
    Library(R.drawable.ic_library_notification, R.color.progress_cloud),
}

internal fun progressPercent(done: Int, total: Int?): Int? = total?.takeIf { it > 0 }?.let {
    (done.coerceIn(0, it) * 100L / it).toInt()
}

internal fun Notification.Builder.buildLiveProgress(
    context: Context, appearance: ProgressAppearance, done: Int, total: Int?, chip: String, promote: Boolean = true,
): Notification {
    val accent = context.getColor(appearance.color)
    setSmallIcon(appearance.icon)
    setColor(accent)
    if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
    if (Build.VERSION.SDK_INT >= 36 && promote) {
        val style = Notification.ProgressStyle()
        val percent = progressPercent(done, total)
        if (percent == null) style.setProgressIndeterminate(true)
        else {
            // Use the platform's default percentage scale across live system surfaces.
            style.setProgress(percent)
            appearance.tracker?.let { tracker ->
                style.setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(accent)))
                    .setProgressTrackerIcon(Icon.createWithResource(context, tracker))
            }
        }
        setStyle(style)
        setShortCriticalText(chip)
        addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
    } else setProgress(total ?: 0, done, total == null)

    val notification = build()
    // The initial Android 16 release used an earlier promotion rule that required colorization.
    return if (Build.VERSION.SDK_INT == 36 && promote && !notification.hasPromotableCharacteristics()) setColorized(true).build()
    else notification
}
