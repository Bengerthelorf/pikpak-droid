package com.snaix.pikpak

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.safeFileName
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.transfer.DurableUpload
import com.snaix.pikpak.transfer.UploadEntry
import com.snaix.pikpak.transfer.UploadIdentity
import com.snaix.pikpak.transfer.UploadSourceUnavailable
import java.time.LocalTime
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
import org.json.JSONObject

internal data class BackupPolicy(
    val tree: Uri? = null,
    val sourceName: String = "",
    val target: Folder? = null,
    val enabled: Boolean = false,
    val wifi: Boolean = true,
    val charging: Boolean = true,
    val start: Int = 0,
    val end: Int = 0,
    val revision: String = "",
) {
    fun inWindow(minute: Int): Boolean = when {
        start == end -> true
        start < end -> minute in start until end
        else -> minute >= start || minute < end
    }
}

internal enum class BackupResult(val label: Int) {
    Disabled(R.string.backup_disabled), Waiting(R.string.backup_waiting), NoAccess(R.string.backup_no_access),
    Account(R.string.backup_account), Locked(R.string.backup_locked), Wifi(R.string.backup_wifi_wait),
    Charging(R.string.backup_charging_wait), Window(R.string.backup_window_wait),
    System(R.string.backup_system_stop), Failed(R.string.backup_failed), Scanned(R.string.backup_scanned),
}

internal data class BackupReport(
    val reason: BackupResult, val sent: Int = 0, val unchanged: Int = 0, val review: Int = 0,
    val skipped: Int = 0, val conflicts: Int = 0, val deferred: Int = 0,
)

internal class BackupSettings(private val context: Context) {
    private fun prefs(owner: String) = context.getSharedPreferences("scheduled-backup-${digestKey(owner)}", Context.MODE_PRIVATE)

    fun read(owner: String): BackupPolicy {
        val value = prefs(owner)
        return BackupPolicy(value.getString("tree", null)?.let(Uri::parse), value.getString("source", "").orEmpty(),
            value.getString("target", null)?.let { Folder(it, value.getString("targetName", "").orEmpty()) },
            value.getBoolean("enabled", false), value.getBoolean("wifi", true), value.getBoolean("charging", true),
            value.getInt("start", 0), value.getInt("end", 0), value.getString("revision", "").orEmpty())
    }

    fun write(owner: String, policy: BackupPolicy): Boolean = prefs(owner).edit()
        .putString("tree", policy.tree?.toString()).putString("source", policy.sourceName)
        .putString("target", policy.target?.id).putString("targetName", policy.target?.name)
        .putBoolean("enabled", policy.enabled).putBoolean("wifi", policy.wifi).putBoolean("charging", policy.charging)
        .putInt("start", policy.start).putInt("end", policy.end).putString("revision", policy.revision).commit()

    fun hasGrant(tree: Uri?): Boolean = tree?.scheme == "content" && DocumentsContract.isTreeUri(tree) &&
        context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    fun take(tree: Uri): Boolean = runCatching {
        if (tree.scheme != "content" || !DocumentsContract.isTreeUri(tree)) return false
        if (!hasGrant(tree)) context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        hasGrant(tree)
    }.getOrDefault(false)

    fun record(owner: String, report: BackupReport) {
        val row = JSONObject().put("reason", report.reason.name).put("sent", report.sent)
            .put("same", report.unchanged).put("review", report.review).put("skipped", report.skipped)
            .put("conflicts", report.conflicts).put("deferred", report.deferred)
        prefs(owner).edit().putString("report", row.toString()).apply()
    }

    fun report(owner: String): BackupReport? = runCatching {
        val row = JSONObject(prefs(owner).getString("report", null) ?: return null)
        BackupReport(BackupResult.valueOf(row.getString("reason")), row.optInt("sent"), row.optInt("same"),
            row.optInt("review"), row.optInt("skipped"), row.optInt("conflicts"), row.optInt("deferred"))
    }.getOrNull()

    fun forget(owner: String) { context.deleteSharedPreferences("scheduled-backup-${digestKey(owner)}") }

    fun blocked(policy: BackupPolicy): BackupResult? {
        if (!policy.enabled) return BackupResult.Disabled
        if (policy.target == null || !hasGrant(policy.tree)) return BackupResult.NoAccess
        val now = LocalTime.now()
        if (!policy.inWindow(now.hour * 60 + now.minute)) return BackupResult.Window
        if (policy.charging && !context.getSystemService(BatteryManager::class.java).isCharging) return BackupResult.Charging
        if (policy.wifi) {
            val network = context.getSystemService(ConnectivityManager::class.java)
            val capabilities = network.getNetworkCapabilities(network.activeNetwork)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return BackupResult.Wifi
        }
        return null
    }
}

internal data class BackupScan(val entries: List<UploadEntry>, val skipped: Int, val deferred: Int)

internal fun scanBackup(
    context: Context, tree: Uri, existing: List<DurableUpload>, checkpoint: () -> Unit,
): BackupScan {
    val root = DocumentFile.fromTreeUri(context, tree) ?: throw UploadSourceUnavailable()
    val resolver = context.contentResolver
    val candidateUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
    val candidates = mutableListOf<Pair<Uri, String>>()
    var skipped = 0
    var deferred = 0
    resolver.query(candidateUri, columns, null, null, null)?.use { rows ->
        while (rows.moveToNext()) {
            checkpoint()
            if (rows.isNull(0) || rows.isNull(1) || rows.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR ||
                !rows.isNull(3) && rows.getLong(3) > MAX_BACKUP_BYTES) {
                skipped++
                continue
            }
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(0))
            candidates.add(uri to safeFileName(rows.getString(1)))
            if (candidates.size > MAX_BACKUP_FILES) throw BackupDeferred()
        }
    } ?: throw UploadSourceUnavailable()
    if (!root.isDirectory || candidates.map { it.first }.distinct().size != candidates.size) throw UploadSourceUnavailable()
    // Files with no receipt first so that confirmed files do not starve newly added ones.
    val known = existing.mapNotNull { it.entries.singleOrNull()?.source }.toSet()
    val entries = ArrayList<UploadEntry>()
    var scannedBytes = 0L
    val started = SystemClock.elapsedRealtime()
    for ((index, candidate) in candidates.sortedWith(compareBy<Pair<Uri, String>> { it.first in known }.thenBy { it.second }).withIndex()) {
        checkpoint()
        if (scannedBytes >= MAX_SCAN_BYTES || SystemClock.elapsedRealtime() - started > 40_000L) {
            deferred = candidates.size - index
            break
        }
        val (uri, name) = candidate
        val identity = try {
            resolver.openInputStream(uri)?.use { raw ->
                val input = object : java.io.FilterInputStream(raw) {
                    var readBytes = 0L
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        super.read(buffer, offset, length).also { read ->
                            if (read > 0) {
                                readBytes += read
                                scannedBytes += read
                                if (readBytes > MAX_BACKUP_BYTES) throw BackupDeferred()
                            }
                        }
                }
                UploadIdentity.read(input) { checkpoint() }
            }
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (_: BackupDeferred) {
            null
        }
        if (identity != null) entries.add(UploadEntry(uri, name, null, identity)) else skipped++
    }
    return BackupScan(entries, skipped, deferred)
}

private const val MAX_BACKUP_FILES = 1_000
private const val MAX_BACKUP_BYTES = 256L * 1024 * 1024
private const val MAX_SCAN_BYTES = MAX_BACKUP_BYTES * 4
internal class BackupDeferred : Exception()
private class BackupBlocked(val reason: BackupResult) : Exception()

class ScheduledBackupJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null
    private var active: JobParameters? = null
    private var runningOwner: String? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (active != null || task?.isCompleted == false) return false
        val app = application as DroidApplication
        val settings = BackupSettings(app)
        active = params
        task = scope.launch {
            try {
                val owner = withContext(Dispatchers.IO) { app.accounts.selectedScope() }
                if (owner == null || key(owner) != params.extras.getString(OWNER)) return@launch
                runningOwner = owner
                val policy = settings.read(owner)
                val report = try {
                    fun checkAllowed() {
                        if (app.appPrivacy.state.value.locked) throw BackupBlocked(BackupResult.Locked)
                        val bound = app.accounts.current.value?.account?.dataScope
                        if (settings.read(owner) != policy || bound != null && bound != owner) throw BackupBlocked(BackupResult.Account)
                        settings.blocked(policy)?.let { throw BackupBlocked(it) }
                    }
                    checkAllowed()
                    val model = app.cloudModel
                    val session = withTimeoutOrNull(20_000) {
                        model.observe { model.starting }.first { !it }
                        model.transferSession()?.takeIf { it.accountScope == owner }
                    } ?: throw BackupBlocked(BackupResult.Account)
                    model.runScheduledBackup(policy, session, ::checkAllowed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (blocked: BackupBlocked) {
                    BackupReport(blocked.reason)
                } catch (_: BackupDeferred) {
                    BackupReport(BackupResult.Scanned, deferred = MAX_BACKUP_FILES + 1)
                } catch (_: SecurityException) {
                    BackupReport(BackupResult.NoAccess)
                } catch (_: UploadSourceUnavailable) {
                    BackupReport(BackupResult.NoAccess)
                } catch (_: Exception) {
                    BackupReport(BackupResult.Failed)
                }
                if (settings.read(owner) == policy && app.accounts.selectedScope() == owner) settings.record(owner, report)
            } finally {
                if (active === params) {
                    active = null
                    runningOwner = null
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) {
            active = null
            runningOwner?.let { owner -> BackupSettings(this).record(owner, BackupReport(BackupResult.System)) }
            runningOwner = null
            task?.cancel()
        }
        return false
    }

    override fun onDestroy() { active = null; scope.cancel(); super.onDestroy() }

    companion object {
        private const val JOB = 0x504b42
        private const val OWNER = "owner"
        private fun key(owner: String) = digestKey("backup-job", owner)

        fun pendingReason(context: Context, owner: String): Int? {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB)?.extras?.getString(OWNER) != key(owner)) return R.string.backup_system_stop
            if (Build.VERSION.SDK_INT >= 28 && context.getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted) {
                return R.string.backup_system_background
            }
            if (Build.VERSION.SDK_INT < 36) return null
            val reasons = runCatching { scheduler.getPendingJobReasons(JOB).toSet() }.getOrDefault(emptySet())
            return when {
                JobScheduler.PENDING_JOB_REASON_EXECUTING in reasons -> R.string.backup_system_running
                JobScheduler.PENDING_JOB_REASON_BACKGROUND_RESTRICTION in reasons ||
                    JobScheduler.PENDING_JOB_REASON_APP_STANDBY in reasons -> R.string.backup_system_background
                JobScheduler.PENDING_JOB_REASON_QUOTA in reasons -> R.string.backup_system_quota
                JobScheduler.PENDING_JOB_REASON_DEVICE_STATE in reasons -> R.string.backup_system_device
                JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CONNECTIVITY in reasons -> R.string.backup_system_network
                else -> null
            }
        }

        fun schedule(context: Context, owner: String?): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val policy = owner?.let { BackupSettings(context).read(it) }
            if (owner == null || policy == null || !policy.enabled || policy.target == null || policy.tree == null) {
                scheduler.cancel(JOB)
                return true
            }
            val network = if (policy.wifi) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            if (scheduler.getPendingJob(JOB)?.let {
                it.extras.getString(OWNER) == key(owner) && it.networkType == network && it.isRequireCharging == policy.charging
            } == true) return true
            return runCatching {
                scheduler.schedule(JobInfo.Builder(JOB, ComponentName(context, ScheduledBackupJob::class.java))
                    .setPersisted(true).setPeriodic(60 * 60 * 1000L).setRequiresCharging(policy.charging)
                    .setRequiredNetworkType(network).setExtras(PersistableBundle().apply { putString(OWNER, key(owner)) })
                    .build()) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
        }
    }
}
