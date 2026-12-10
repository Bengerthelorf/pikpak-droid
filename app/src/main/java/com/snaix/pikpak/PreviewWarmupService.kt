package com.snaix.pikpak

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.CloudApi
import com.snaix.pikpak.drive.DriveSearchCache
import com.snaix.pikpak.drive.preview.*
import com.snaix.pikpak.notification.CacheWarmupNotification
import com.snaix.pikpak.notification.finishCacheForeground
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.transfer.TransferHistory
import com.snaix.pikpak.transfer.TransferOwnerChanged
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PreviewWarmupService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private var warmup: PreviewWarmup? = null
    private var latestStart = 0
    private var stopping: String? = null
    private var destroyed = false
    private var lastPosted = 0L

    override fun onCreate() {
        super.onCreate()
        val privacy = (application as DroidApplication).appPrivacy
        scope.launch {
            privacy.state.map { it.enabled }.distinctUntilChanged().collect {
                val current = state.value
                val target = current.target
                if (work != null && target != null) getSystemService(NotificationManager::class.java)
                    .notify(CacheWarmupNotification.id(target), CacheWarmupNotification.build(this@PreviewWarmupService, current))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        if (intent?.action == CANCEL && appPrivacy?.state?.value?.locked == true) {
            if (work == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == CANCEL || intent == null) {
            if (work == null) {
                mutableState.value = mutableState.value.copy(running = false, summary = appString(R.string.model_cache_stopped))
                stopSelfResult(startId)
            } else requestStop(appString(R.string.model_cache_stopped))
            return START_NOT_STICKY
        }
        if (work != null) return START_NOT_STICKY
        val accounts = (application as DroidApplication).accounts
        val stamp = accounts.current.value
        if (stamp == null || stamp.generation != intent.getStringExtra(TransferService.ACCOUNT_GENERATION)) {
            if (state.value.running) mutableState.value = CacheWarmupState(summary = appString(R.string.model_cache_stopped))
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val target = CacheWarmupTarget.entries.firstOrNull { it.name == intent.getStringExtra(TARGET) }
            ?: CacheWarmupTarget.Directory
        val notificationId = CacheWarmupNotification.id(target)
        val initial = CacheWarmupState(true, appString(R.string.model_cache_preparing), target = target)
        mutableState.value = initial
        startForeground(notificationId, CacheWarmupNotification.build(this, initial))
        val history = TransferHistory(this)
        val owner = intent.getStringExtra(OWNER)
        stopping = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val summary = try {
                check(owner != null && owner == stamp.account.dataScope && accounts.isCurrent(stamp) &&
                    history.currentAccountScope() == owner) { appString(R.string.model_cache_account_changed) }
                val requestedGeneration = intent.getLongExtra(PREVIEW_GENERATION, 0L)
                val runner = PreviewWarmup(this@PreviewWarmupService, CloudApi(this@PreviewWarmupService, accounts).boundTo(stamp),
                    owner, { history.currentAccountScope().takeIf { accounts.isCurrent(stamp) } },
                    listingOwner = history::verifiedAccountScope,
                    previewsStillRequested = { requestedGeneration == previewGeneration.get() },
                    onIndexSynced = { if (accounts.isCurrent(stamp)) mutableIndexCommits.tryEmit(Unit) })
                warmup = runner
                runner.run(target) { next ->
                    withContext(Dispatchers.Main.immediate) {
                        if (stopping == null && accounts.isCurrent(stamp)) {
                            val previous = mutableState.value
                            val update = next.copy(target = target)
                            mutableState.value = update
                            val now = SystemClock.elapsedRealtime()
                            if (previous.stage != update.stage || previous.total != update.total || now - lastPosted >= 1000) {
                                getSystemService(NotificationManager::class.java)
                                    .notify(notificationId, CacheWarmupNotification.build(this@PreviewWarmupService, update))
                                lastPosted = now
                            }
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                stopping ?: appString(R.string.model_cache_stopped)
            } catch (error: Exception) {
                error.message?.let { appString(R.string.model_cache_partial, it) } ?: appString(R.string.model_cache_retry)
            }
            if (!destroyed) {
                mutableState.value = CacheWarmupState(summary = summary, target = target)
                warmup = null
                work = null
                val result = if (accounts.isCurrent(stamp)) CacheWarmupNotification.result(this@PreviewWarmupService, target, summary) else null
                finishCacheForeground(notificationId, result)
                stopSelfResult(latestStart)
            }
        }
        work = job
        job.start()
        return START_NOT_STICKY
    }

    private fun requestStop(message: String) {
        if (work == null || stopping != null) return
        stopping = message
        mutableState.value = mutableState.value.copy(summary = appString(R.string.model_cache_stopping))
        // The native index call blocks its IO thread. Signal its token on a different thread.
        warmup?.let { runner -> Dispatchers.IO.dispatch(EmptyCoroutineContext) { runner.cancel() } }
        work?.cancel()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        requestStop(appString(R.string.model_cache_system_stop))
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        requestStop(appString(R.string.model_cache_stopped))
        scope.cancel()
        if (mutableState.value.running) {
            mutableState.value = mutableState.value.copy(running = false, summary = stopping ?: appString(R.string.model_cache_stopped))
        }
        super.onDestroy()
    }

    companion object {
        private const val CANCEL = "com.snaix.pikpak.CANCEL_PREVIEW_WARMUP"
        private const val OWNER = "owner"
        private const val TARGET = "target"
        private const val PREVIEW_GENERATION = "preview_generation"
        private val previewGeneration = AtomicLong()
        private val mutableIndexCommits = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        internal val indexCommits = mutableIndexCommits.asSharedFlow()
        private val mutableState = MutableStateFlow(CacheWarmupState())
        internal val state = mutableState.asStateFlow()
        private val mutableClearingDirectory = MutableStateFlow(false)
        internal val clearingDirectory = mutableClearingDirectory.asStateFlow()

        internal fun start(context: Context, target: CacheWarmupTarget) {
            if (state.value.running || clearingDirectory.value) return
            val app = context.applicationContext as DroidApplication
            val stamp = app.accounts.current.value ?: return
            if (app.appPrivacy.state.value.locked) return
            val intent = Intent(context, PreviewWarmupService::class.java)
                .putExtra(OWNER, stamp.account.dataScope)
                .putExtra(TransferService.ACCOUNT_GENERATION, stamp.generation)
                .putExtra(TARGET, target.name)
                .putExtra(PREVIEW_GENERATION, previewGeneration.get())
            mutableState.value = CacheWarmupState(true, appString(R.string.model_cache_preparing), target = target)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: RuntimeException) {
                mutableState.value = CacheWarmupState(summary = appString(R.string.model_cache_start_failed), target = target)
                throw error
            }
        }

        internal suspend fun clearPreviewCache(context: Context): PreviewCacheUsage = withContext(Dispatchers.IO) {
            previewGeneration.incrementAndGet()
            val usage = PreviewDiskCache(context) { null }.clear()
            resetFinishedState()
            usage
        }

        internal suspend fun clearDirectoryIndex(context: Context, stamp: AccountSession?): Boolean =
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                val app = context.applicationContext as DroidApplication
                if (app.appPrivacy.state.value.locked || state.value.running || clearingDirectory.value ||
                    stamp == null || app.accounts.current.value != stamp) return@withContext false
                mutableClearingDirectory.value = true
                try {
                    withContext(Dispatchers.IO) {
                        val history = TransferHistory(context)
                        history.withOwner {
                            val owner = stamp.account.dataScope
                            if (history.currentAccountScope() != owner) throw TransferOwnerChanged()
                            DriveSearchCache(context).clearAccountIndex(CloudApi(context, app.accounts).boundTo(stamp), true, owner)
                        }
                    }
                    resetFinishedState()
                    true
                } finally {
                    mutableClearingDirectory.value = false
                }
            }

        internal fun resetFinishedState() {
            val previous = mutableState.value
            if (!previous.running) mutableState.compareAndSet(previous, CacheWarmupState())
        }

        internal fun cancelIntent(context: Context): Intent =
            Intent(context, PreviewWarmupService::class.java).setAction(CANCEL)

        internal fun cancel(context: Context) {
            context.startService(cancelIntent(context))
        }

        internal fun cancelIfRunning(context: Context) {
            if (state.value.running) cancel(context)
        }

        internal fun stopForAccountChange(context: Context) {
            context.stopService(Intent(context, PreviewWarmupService::class.java))
            val manager = context.getSystemService(NotificationManager::class.java)
            CacheWarmupTarget.entries.forEach { manager.cancel(CacheWarmupNotification.id(it)) }
            mutableState.value = CacheWarmupState()
        }
    }
}
