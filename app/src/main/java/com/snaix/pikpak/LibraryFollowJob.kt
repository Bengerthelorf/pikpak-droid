package com.snaix.pikpak

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.core.app.NotificationCompat
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.LibraryNotice
import com.snaix.pikpak.share.ShareFollowUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class LibraryFollowJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val expected = params.extras.getString(OWNER) ?: return false
        val app = application as DroidApplication
        if (app.appPrivacy.state.value.locked) return false
        active = params
        work = scope.launch {
            try {
                val owner = withContext(Dispatchers.IO) { app.accounts.selectedScope() }
                if (owner != null && tag(owner) == expected && !app.appPrivacy.state.value.locked) {
                    val model = app.cloudModel
                    val ready = withTimeoutOrNull(20_000) {
                        model.observe { model.starting }.first { !it }
                        true
                    } ?: false
                    if (ready) {
                        try {
                            model.scanFollowedLibrary(owner)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A drive failure must not prevent an independent share check.
                        }
                        model.scanFollowedShares(owner)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Leave the persisted baseline intact. The next scheduled scan can retry.
            } finally {
                if (active === params) {
                    active = null
                    work = null
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) {
            active = null
            work?.cancel()
            work = null
        }
        return false
    }

    override fun onDestroy() {
        active = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val OWNER = "owner"
        private const val JOB = 0x504b4c
        private const val NOTICE = 1
        private const val CHANNEL = "media_library_updates"
        private const val INTERVAL = 60 * 60 * 1000L
        private fun tag(owner: String) = "library-" + digestKey("library-follow", owner)
        private fun tag(owner: String, source: String) = "${tag(owner)}-${digestKey(source)}"
        private fun shareTag(owner: String) = "share-" + digestKey("share-follow", owner)
        private fun shareTag(owner: String, key: String) = "${shareTag(owner)}-${digestKey(key)}"

        internal fun schedule(context: Context, owner: String?) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (owner == null) {
                scheduler.cancel(JOB)
                return
            }
            val value = tag(owner)
            if (scheduler.getPendingJob(JOB)?.extras?.getString(OWNER) == value) return
            scheduler.schedule(JobInfo.Builder(JOB, ComponentName(context, LibraryFollowJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(INTERVAL)
                .setExtras(PersistableBundle().apply { putString(OWNER, value) }).build())
        }

        internal fun post(context: Context, owner: String, notice: LibraryNotice) {
            postNotice(context, tag(owner, notice.source), context.getString(R.string.library_updates),
                context.resources.getQuantityString(R.plurals.library_new_files, notice.count, notice.count))
        }

        internal fun postShare(context: Context, owner: String, update: ShareFollowUpdate) {
            postNotice(context, shareTag(owner, update.key), context.getString(R.string.follow_share_notification),
                context.resources.getQuantityString(R.plurals.follow_share_new_files, update.count, update.count))
        }

        private fun postNotice(context: Context, tag: String, title: String, body: String) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.library_updates),
                NotificationManager.IMPORTANCE_DEFAULT))
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_transfer_cloud)
                .setContentTitle(title).setContentText(body).setContentIntent(open)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_transfer_cloud).setContentTitle(title).build())
                .setAutoCancel(true).build()
            try {
                manager.notify(tag, NOTICE, notification)
            } catch (_: SecurityException) {
                // Notification permission can be revoked after the availability check.
            }
        }

        internal fun clear(context: Context, owner: String, source: String? = null) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (source != null) manager.cancel(tag(owner, source), NOTICE)
            else manager.activeNotifications.filter { it.id == NOTICE && it.tag?.startsWith("${tag(owner)}-") == true }
                .forEach { manager.cancel(it.tag, it.id) }
        }

        internal fun clearShare(context: Context, owner: String, key: String? = null) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (key != null) manager.cancel(shareTag(owner, key), NOTICE)
            else manager.activeNotifications.filter { it.id == NOTICE && it.tag?.startsWith("${shareTag(owner)}-") == true }
                .forEach { manager.cancel(it.tag, it.id) }
        }
    }
}
