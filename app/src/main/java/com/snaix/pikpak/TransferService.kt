package com.snaix.pikpak

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class TransferNotice(val title: String, val text: String, val percent: Int?, val chip: String? = null)
internal data class TransferRef(val tab: TaskTab, val id: String, val owner: String) {
    val tag get() = "${tab.name}/$owner/$id"

    fun notification(context: Context, state: TransferNotice): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "file_transfers"
        manager.createNotificationChannel(NotificationChannel(channel, context.getString(R.string.transfer_channel),
            NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null); enableVibration(false) })
        val route = Intent(context, MainActivity::class.java).setAction(TransferService.DETAIL)
            .setData(Uri.Builder().scheme("pikpak-transfer").authority("detail").appendPath(tag).build())
            .putExtra("owner", owner).putExtra("tab", tab.name).putExtra("task", id)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(context, 0, route, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val appearance = when (tab) {
            TaskTab.Cloud -> ProgressAppearance.Cloud
            TaskTab.Download -> ProgressAppearance.Download
            TaskTab.Upload -> ProgressAppearance.Upload
        }
        val builder = Notification.Builder(context, channel)
            .setContentTitle(state.title)
            .setContentText(state.text)
            .setSubText(tab.title.takeUnless { it == state.title })
            .setContentIntent(tap).setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
        val percent = state.percent?.coerceIn(0, 100)
        val chip = state.chip ?: percent?.let { "$it%" } ?: context.getString(R.string.transfer_short_waiting)
        return builder.buildLiveProgress(context, appearance, percent ?: 0, percent?.let { 100 }, chip)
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
    private val model get() = (application as DroidApplication).cloudModel

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val tab = TaskTab.entries.find { it.name == intent?.getStringExtra("tab") }
        val id = intent?.getStringExtra("task")
        val owner = intent?.getStringExtra("owner")
        if (tab == null || id == null || owner == null) { stopSelfResult(startId); return START_NOT_STICKY }
        val ref = TransferRef(tab, id, owner)
        val initial = TransferNotice(tab.title, getString(R.string.ui_waiting_for_status), null)
        watching.putIfAbsent(ref, initial)
        if (primary == null) {
            primary = ref
            startForeground(FRONT, ref.notification(this, initial))
        }
        if (tab == TaskTab.Cloud && ref !in cloudJobs) {
            cloudJobs[ref] = scope.launch {
                var lastSuccess = SystemClock.elapsedRealtime()
                while (model.signedIn && model.transferAccountScope() == owner) {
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
                    if (!model.signedIn || model.transferAccountScope() != key.owner) {
                        watching.remove(key)
                    } else if (key.tab != TaskTab.Cloud) {
                        val item = model.localTransfers.find { it.id == key.id }
                        if (item == null || item.status !in setOf(TransferStatus.Queued, TransferStatus.Running,
                                TransferStatus.Pausing, TransferStatus.Cancelling)) { watching.remove(key); continue }
                        watching[key] = item.notice()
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
                watching.forEach { (key, state) ->
                    if (posted[key] != state || key == lead && lead != primary) {
                        val n = key.notification(this@TransferService, state)
                        if (key == lead) startForeground(FRONT, n) else manager.notify(key.tag, SECONDARY, n)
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
        watching.keys.filter { it.tab != TaskTab.Cloud }.forEach {
            if (it.tab == TaskTab.Download) model.pauseTransfer(it.id) else model.cancelTransfer(it.id)
        }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        val manager = getSystemService(NotificationManager::class.java)
        posted.keys.forEach { manager.cancel(it.tag, SECONDARY) }
        super.onDestroy()
    }

    companion object {
        internal const val DETAIL = "com.snaix.pikpak.TRANSFER_DETAIL"
        private const val FRONT = 7410
        private const val SECONDARY = 7411

        internal fun watch(context: Context, tab: TaskTab, id: String, owner: String) {
            val request = Intent(context, TransferService::class.java).putExtra("task", id)
                .putExtra("tab", tab.name).putExtra("owner", owner)
            // A picker or server response can arrive after the activity has moved to the background.
            try { context.startForegroundService(request) } catch (_: IllegalStateException) { }
        }
    }
}
