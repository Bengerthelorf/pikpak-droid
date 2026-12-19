package com.snaix.pikpak

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.notification.ProgressAppearance
import com.snaix.pikpak.notification.buildLiveProgress
import com.snaix.pikpak.transfer.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class TransferNotice(
    val title: String, val text: String, val percent: Int?, val chip: String? = null,
    val command: TransferNoticeCommand? = null, val ongoing: Boolean = true,
)
internal data class TransferNoticePolicy(
    val appLockEnabled: Boolean,
    val deviceLocked: Boolean,
    val notificationsAllowed: Boolean,
    val promotionAllowed: Boolean,
) {
    companion object {
        fun read(context: Context, screenOff: Boolean = false): TransferNoticePolicy {
            val manager = context.getSystemService(NotificationManager::class.java)
            val allowed = manager.areNotificationsEnabled() &&
                manager.getNotificationChannel("file_transfers")?.importance != NotificationManager.IMPORTANCE_NONE
            return TransferNoticePolicy(
                context.appPrivacy?.state?.value?.enabled == true,
                screenOff || context.getSystemService(KeyguardManager::class.java).isDeviceLocked,
                allowed,
                allowed && Build.VERSION.SDK_INT >= 36 && manager.canPostPromotedNotifications(),
            )
        }
    }
}

internal data class TransferRef(
    val tab: TaskTab, val id: String, val owner: String, val generation: String? = null,
    val restoreId: String? = null,
) {
    val tag get() = "${tab.name}/$owner/$id"

    fun notification(context: Context, state: TransferNotice, policy: TransferNoticePolicy = TransferNoticePolicy.read(context)): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "file_transfers"
        manager.createNotificationChannel(NotificationChannel(channel, context.getString(R.string.transfer_channel),
            NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null); enableVibration(false) })
        val route = Intent(context, MainActivity::class.java).setAction(TransferService.DETAIL)
            .setData(Uri.Builder().scheme("pikpak-transfer").authority("detail")
                .appendPath(tag).appendPath(generation.orEmpty()).build())
            .putExtra("owner", owner).putExtra("tab", tab.name).putExtra("task", id)
            .putExtra(TransferService.ACCOUNT_GENERATION, generation)
            .putExtra(TransferService.DETAIL_SELECTION, restoreId)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(context, 0, route, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val public = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_transfer_cloud)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.privacy_notification))
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .build()
        val generic = policy.appLockEnabled || policy.deviceLocked || !policy.notificationsAllowed
        val appearance = when (tab) {
            TaskTab.Cloud -> ProgressAppearance.Cloud
            TaskTab.Download -> ProgressAppearance.Download
            TaskTab.Upload -> ProgressAppearance.Upload
        }
        val builder = Notification.Builder(context, channel)
            .setContentTitle(if (generic) context.getString(R.string.app_name) else state.title)
            .setContentText(if (generic) context.getString(R.string.privacy_notification) else state.text)
            .setSubText(if (generic) null else tab.title.takeUnless { it == state.title })
            .setPublicVersion(public)
            .setContentIntent(tap).setOnlyAlertOnce(true).setOngoing(state.ongoing).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
        if (!generic) state.command?.let { command ->
            val label = when (command.action) {
                TransferAction.Pause -> R.string.transfer_notice_pause
                TransferAction.Resume -> R.string.transfer_notice_resume
                else -> error("Invalid transfer notification action")
            }
            builder.addAction(Notification.Action.Builder(null, context.getString(label), command.intent(context)).build())
        }
        val percent = state.percent?.coerceIn(0, 100).takeUnless { policy.appLockEnabled || !policy.notificationsAllowed }
        val chip = state.chip.takeUnless { generic } ?: percent?.let { "$it%" }
            ?: context.getString(R.string.transfer_short_waiting)
        return builder.buildLiveProgress(context, appearance, percent ?: 0, percent?.let { 100 }, chip,
            promote = policy.promotionAllowed && !policy.appLockEnabled)
    }
}

class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val watching = linkedMapOf<TransferRef, TransferNotice>()
    private val cloudJobs = mutableMapOf<TransferRef, Job>()
    private var renderer: Job? = null
    private val posted = mutableMapOf<TransferRef, TransferNotice>()
    private var primary: TransferRef? = null
    private var lastStart = 0
    private var screenOff = false
    private var lastPolicy: TransferNoticePolicy? = null
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOff = intent.action == Intent.ACTION_SCREEN_OFF
            renderPolicy()
        }
    }
    private val model get() = (application as DroidApplication).cloudModel

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(screen, filter)
        val privacy = (application as DroidApplication).appPrivacy
        scope.launch { privacy.state.map { it.enabled }.distinctUntilChanged().collect { renderPolicy() } }
    }

    private fun renderPolicy() {
        val policy = TransferNoticePolicy.read(this, screenOff)
        if (lastPolicy == policy) return
        lastPolicy = policy
        for ((ref, notice) in posted) {
            if (ref.generation == model.accountSession()?.generation) publish(ref, notice, ref == primary, policy)
        }
    }

    private fun publish(ref: TransferRef, notice: TransferNotice, foreground: Boolean, policy: TransferNoticePolicy) {
        val manager = getSystemService(NotificationManager::class.java)
        if (!foreground && !policy.notificationsAllowed) {
            manager.cancel(ref.tag, SECONDARY)
            return
        }
        val notification = ref.notification(this, notice, policy)
        if (foreground) startForeground(FRONT, notification) else manager.notify(ref.tag, SECONDARY, notification)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val tab = TaskTab.entries.find { it.name == intent?.getStringExtra("tab") }
        val id = intent?.getStringExtra("task")
        val owner = intent?.getStringExtra("owner")
        if (tab == null || id == null || owner == null) { stopSelfResult(startId); return START_NOT_STICKY }
        val stamp = model.accountSession()
        if (stamp == null || stamp.generation != intent?.getStringExtra(ACCOUNT_GENERATION) || stamp.account.dataScope != owner) {
            if (watching.isEmpty()) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val ref = TransferRef(tab, id, owner, stamp.generation, stamp.restoreId)
        val initial = TransferNotice(tab.title, getString(R.string.ui_waiting_for_status), null)
        watching.putIfAbsent(ref, initial)
        if (primary == null) {
            primary = ref
            publish(ref, initial, foreground = true, TransferNoticePolicy.read(this, screenOff))
        }
        if (tab == TaskTab.Cloud && ref !in cloudJobs) {
            cloudJobs[ref] = scope.launch {
                var lastSuccess = SystemClock.elapsedRealtime()
                while (model.signedIn && model.isCurrentAccount(stamp)) {
                    try {
                        val task = model.cloudTaskSnapshot(id, owner)
                        if (task != null) {
                            val phase = task.optString("phase")
                            if (phase in setOf("PHASE_TYPE_COMPLETE", "PHASE_TYPE_ERROR", "PHASE_TYPE_PAUSED")) break
                            watching[ref] = task.cloudNotice()
                            lastSuccess = SystemClock.elapsedRealtime()
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { watching[ref] = initial }
                    if (SystemClock.elapsedRealtime() - lastSuccess > 5 * 60_000) break
                    delay(5000)
                }
                watching.remove(ref)
            }
        }
        if (renderer?.isActive != true) renderer = scope.launch {
            while (true) {
                for (key in watching.keys.toList()) {
                    if (!model.signedIn || model.accountSession()?.generation != key.generation) {
                        watching.remove(key)
                    } else if (key.tab != TaskTab.Cloud) {
                        val item = model.localTransfers.find { it.id == key.id && it.tab == key.tab }
                        if (item?.status == TransferStatus.Paused) {
                            if (item.allows(TransferAction.Resume)) postPaused(this@TransferService, key, item, screenOff)
                            watching.remove(key)
                            continue
                        }
                        if (item == null || item.status !in setOf(TransferStatus.Queued, TransferStatus.Running,
                                TransferStatus.Pausing, TransferStatus.Cancelling)) { watching.remove(key); continue }
                        val command = TransferNoticeCommand.forNotice(key, item)
                        watching[key] = item.notice().copy(command = command)
                    }
                }
                val manager = getSystemService(NotificationManager::class.java)
                val lead = watching.keys.firstOrNull()
                for (key in posted.keys.toList()) {
                    if (key !in watching || key == lead && key != primary) {
                        manager.cancel(key.tag, SECONDARY)
                        posted.remove(key)
                    }
                }
                cloudJobs.keys.filter { it !in watching }.forEach { cloudJobs.remove(it)?.cancel() }
                if (lead == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelfResult(lastStart); break }
                renderPolicy()
                val policy = checkNotNull(lastPolicy)
                watching.forEach { (key, state) ->
                    if (posted[key] != state || key == lead && lead != primary) {
                        publish(key, state, key == lead, policy)
                        posted[key] = state
                    }
                }
                primary = lead
                delay(1000)
            }
            renderer = null
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        watching.keys.filter { it.tab != TaskTab.Cloud && it.generation == model.accountSession()?.generation }.forEach {
            if (it.tab == TaskTab.Download) model.pauseTransfer(it.id) else model.cancelTransfer(it.id)
        }
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(screen)
        scope.cancel()
        val manager = getSystemService(NotificationManager::class.java)
        posted.keys.forEach { manager.cancel(it.tag, SECONDARY) }
        super.onDestroy()
    }

    companion object {
        internal const val DETAIL = "com.snaix.pikpak.TRANSFER_DETAIL"
        internal const val ACCOUNT_GENERATION = "account_generation"
        internal const val DETAIL_SELECTION = "detail_selection"
        private const val FRONT = 7410
        private const val SECONDARY = 7411

        private val paused = mutableMapOf<TransferRef, TransferNotice>()
        private const val PAUSED = 7412

        private fun postPaused(context: Context, ref: TransferRef, item: LocalTransfer, screenOff: Boolean) {
            val command = TransferNoticeCommand.forNotice(ref, item) ?: return
            // Keep the paused card independent of the foreground data-sync service.
            val notice = TransferNotice(item.tab.title, item.status.label, null, command = command, ongoing = false)
            paused[ref] = notice
            renderPaused(context, ref, notice, TransferNoticePolicy.read(context, screenOff))
        }

        private fun renderPaused(context: Context, ref: TransferRef, notice: TransferNotice, policy: TransferNoticePolicy) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (policy.notificationsAllowed) {
                manager.notify(ref.tag, PAUSED, ref.notification(context, notice, policy.copy(promotionAllowed = false)))
            } else manager.cancel(ref.tag, PAUSED)
        }

        internal fun refreshPausedPrivacy(context: Context, screenOff: Boolean = false) {
            if (paused.isEmpty()) return
            val policy = TransferNoticePolicy.read(context, screenOff)
            paused.forEach { (ref, notice) -> renderPaused(context, ref, notice, policy) }
        }

        internal fun dismissPaused(context: Context, id: String) {
            val manager = context.getSystemService(NotificationManager::class.java)
            for (ref in paused.keys.filter { it.id == id }) {
                paused.remove(ref)
                manager.cancel(ref.tag, PAUSED)
            }
        }

        internal fun stop(context: Context) {
            paused.keys.map(TransferRef::id).forEach { dismissPaused(context, it) }
            context.stopService(Intent(context, TransferService::class.java))
        }

        internal fun watch(context: Context, tab: TaskTab, id: String, owner: String) {
            val stamp = (context.applicationContext as DroidApplication).accounts.current.value ?: return
            if (stamp.account.dataScope != owner) return
            val request = Intent(context, TransferService::class.java).putExtra("task", id)
                .putExtra("tab", tab.name).putExtra("owner", owner)
                .putExtra(ACCOUNT_GENERATION, stamp.generation)
            // A picker or server response can arrive after the activity has moved to the background.
            try {
                context.startForegroundService(request)
            } catch (_: IllegalStateException) {
            } catch (_: SecurityException) {
                // The local queue continues to expose progress when Android refuses the notification service.
            }
        }
    }
}
