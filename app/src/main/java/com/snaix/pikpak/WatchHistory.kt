package com.snaix.pikpak

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class WatchRecord(
    val eventId: String?, val fileId: String, val title: String,
    val positionMs: Long?, val durationMs: Long?, val updatedAt: String?,
) {
    val finished: Boolean get() = durationMs != null && durationMs > 0 && positionMs != null &&
        durationMs - positionMs <= minOf(5_000L, durationMs / 20)
    val resumeMs: Long get() {
        val position = positionMs ?: return 0
        if (position <= 3_000 || (durationMs != null && durationMs > 0 && durationMs - position <= 10_000)) return 0
        return position
    }

    fun toJson() = JSONObject().put("event_id", eventId).put("file_id", fileId).put("name", title)
        .put("position_ms", positionMs).put("duration_ms", durationMs).put("updated_at", updatedAt)

    companion object {
        fun from(item: JSONObject): WatchRecord? {
            val id = item.stringOrNull("file_id") ?: return null
            return WatchRecord(item.stringOrNull("event_id"), id, item.stringOrNull("name") ?: id,
                item.optLong("position_ms", -1L).takeIf { it >= 0 }, item.optLong("duration_ms", -1L).takeIf { it > 0 },
                item.stringOrNull("updated_at"))
        }
    }
}

internal data class WatchPage(val events: List<WatchRecord>, val next: String?) {
    companion object {
        fun from(value: Any?): WatchPage {
            val page = value as? JSONObject ?: throw CloudError("invalid_response", appString(R.string.ui_load_failed))
            val items = page.optJSONArray("events") ?: throw CloudError("invalid_response", appString(R.string.ui_load_failed))
            return WatchPage(items.objects().mapNotNull(WatchRecord::from), page.stringOrNull("next_page_token"))
        }
    }
}

internal class WatchHistory(context: Context) {
    private val cache = context.getSharedPreferences("cloud_watch_history", Context.MODE_PRIVATE)
    private val legacy = context.getSharedPreferences("playback_positions", Context.MODE_PRIVATE)

    init {
        synchronized(legacy) {
            if (!legacy.contains(LEGACY_OWNER) && legacy.all.isNotEmpty()) {
                legacy.edit().putString(LEGACY_OWNER, TransferHistory(context).verifiedAccountScope().orEmpty()).apply()
            }
        }
    }

    fun cached(owner: String?): List<WatchRecord> {
        val encoded = owner?.let { cache.getString(it, null) } ?: return emptyList()
        return runCatching { JSONArray(encoded) }.getOrNull().objects().mapNotNull(WatchRecord::from)
    }

    fun cacheFirstPage(owner: String?, records: List<WatchRecord>) {
        if (owner != null) cache.edit().putString(owner, JSONArray(records.map(WatchRecord::toJson)).toString()).apply()
    }

    // Older selected cores keep their original single-file resume behavior. These offsets
    // are never published as cloud history; the server's record takes priority when available.
    fun legacyPosition(owner: String?, fileId: String): Long {
        if (owner == null) return 0L
        val key = "@resume:$owner:$fileId"
        if (legacy.contains(key)) return legacy.getLong(key, 0L)
        return if (owner == legacy.getString(LEGACY_OWNER, null)) legacy.getLong(fileId, 0L) else 0L
    }

    fun saveLegacyPosition(owner: String, fileId: String, position: Long, duration: Long, ended: Boolean) {
        if (duration <= 0) return
        val resume = if (ended || position < 3_000 || duration - position < 5_000L) 0L else position
        legacy.edit().putLong("@resume:$owner:$fileId", resume).apply()
    }

    fun retireLegacyPosition(owner: String, fileId: String) {
        val edit = legacy.edit().remove("@resume:$owner:$fileId")
        if (owner == legacy.getString(LEGACY_OWNER, null)) edit.remove(fileId)
        edit.apply()
    }

    companion object { private const val LEGACY_OWNER = "@account-scope" }
}

internal fun Gateway.watchOwner(): String = (call("playback_owner") as? String)?.takeIf { it.isNotBlank() }
    ?: throw CloudError("owner_unavailable", appString(R.string.watch_requires_signin))

internal fun Gateway.deviceScopedPlaybackLinks(identity: TransferHistory, expectedScope: String, id: String): JSONObject =
    identity.withOwner {
        if (identity.currentAccountScope() != expectedScope) throw CloudError("owner_changed", appString(R.string.watch_owner_changed))
        call("links", "id" to id) as JSONObject
    }

internal fun Gateway.watchPage(owner: String, token: String? = null): WatchPage {
    val args = mutableListOf<Pair<String, Any?>>("owner" to owner, "limit" to 100)
    if (token != null) args += "page_token" to token
    return WatchPage.from(call("playback_history", *args.toTypedArray()))
}

internal fun Gateway.watchProgress(owner: String, fileId: String): WatchRecord? =
    when (val value = call("playback_progress", "owner" to owner, "id" to fileId)) {
        null -> null
        is JSONObject -> WatchRecord.from(value)?.takeIf { it.fileId == fileId }
            ?: throw CloudError("invalid_response", appString(R.string.ui_load_failed))
        else -> throw CloudError("invalid_response", appString(R.string.ui_load_failed))
    }

internal data class WatchStart(
    val position: Long, val verified: Boolean, val warning: Int = 0, val owner: String? = null,
    val baselineMs: Long? = null, val lookupTicket: String? = null, val legacyScope: String? = null,
    val deviceScope: String? = null,
)

// Main-thread handoff. A slow lookup keeps running after playback starts. Restored players
// and evicted tickets can repeat the lookup through the same owner-bound gateway.
internal object WatchLookups {
    private data class Read(val owner: String, val id: String, val result: Deferred<WatchRecord?>)
    private val reads = LinkedHashMap<String, Read>()
    fun retain(owner: String, id: String, result: Deferred<WatchRecord?>): String {
        if (reads.size >= 8) reads.remove(reads.keys.first())?.result?.cancel()
        val ticket = UUID.randomUUID().toString()
        reads[ticket] = Read(owner, id, result)
        return ticket
    }
    fun take(ticket: String?, owner: String, id: String): Deferred<WatchRecord?>? {
        val read = ticket?.let(reads::remove) ?: return null
        return read.result.takeIf { read.owner == owner && read.id == id }
    }
}

internal class WatchReporter(
    private val app: Context, private val api: Gateway, private val owner: String, private val fileId: String,
    private val start: WatchStart,
) {
    private val identity = TransferHistory(app)
    private val deviceAccount = identity.verifiedAccountScope()
    private var lateLookup = WatchLookups.take(start.lookupTicket, owner, fileId)
    private var needsVerification = !start.verified
    private var hasBaseline = start.verified
    private var baselineMs = start.baselineMs
    private var uncertainWriteMs: Long? = null
    private var stopped = false
    private var notified = 0
    private var lastCheckpoint: Pair<Long, Long>? = null

    // Media3 delivers these callbacks on the main thread. A slot survives Activity destruction
    // so a final pause can wait out the per-file cooldown or a temporary connection failure.
    fun checkpoint(position: Long, duration: Long, ended: Boolean) {
        if (stopped || duration < 1_000 || position < 1_000) return
        val at = if (ended) duration else position.coerceAtMost(duration)
        val sample = at / 1_000 to duration / 1_000
        if (sample == lastCheckpoint) return
        lastCheckpoint = sample
        val key = owner to fileId
        val slot = slots.getOrPut(key) { Slot() }
        slot.pending = Report(this, at, duration)
        if (slot.job?.isActive == true) return
        slot.job = scope.launch {
            while (true) {
                delay((slot.availableAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                val report = slot.pending ?: break
                slot.pending = null
                val sender = report.session
                if (sender.stopped) continue
                try {
                    if (!sender.confirmBaseline()) {
                        // Another client moved this file. New playback samples can recheck,
                        // while a closed player leaves the confirmed cloud position alone.
                        sender.notifyOnce(R.string.watch_newer_position)
                        slot.availableAt = SystemClock.elapsedRealtime() + 30_000
                        continue
                    }
                    sender.send(report)
                    slot.failures = 0
                    sender.notified = 0
                    slot.availableAt = SystemClock.elapsedRealtime() + COOLDOWN_MS
                    changed.tryEmit(sender.owner)
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Exception) {
                    if (error is TransferOwnerChanged || (error is CloudError && error.code == "owner_changed")) {
                        sender.stopped = true
                    } else {
                        sender.needsVerification = true
                        sender.notifyOnce(R.string.watch_sync_failed)
                        slot.retry(report)
                    }
                }
            }
            slots.remove(key)
        }
    }

    private suspend fun confirmBaseline(): Boolean {
        if (!needsVerification) return true
        val retained = lateLookup
        lateLookup = null
        val remote = if (retained != null && !retained.isCancelled) {
            try { retained.await() } catch (e: CancellationException) {
                // The original ViewModel may have disappeared with its read.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                readCurrent()
            }
        } else readCurrent()
        val remoteMs = remote?.positionMs
        val matches = if (!hasBaseline) {
            remote == null || remote.resumeMs / 1_000 == start.position / 1_000
        } else {
            remoteMs == baselineMs ||
                (remoteMs != null && uncertainWriteMs?.div(1_000) == remoteMs / 1_000)
        }
        if (matches) {
            hasBaseline = true
            baselineMs = remoteMs
            uncertainWriteMs = null
            needsVerification = false
        }
        return matches
    }

    private suspend fun readCurrent(): WatchRecord? = withContext(Dispatchers.IO) {
        identity.withOwner {
            if (identity.verifiedAccountScope() != deviceAccount) throw TransferOwnerChanged()
            api.watchProgress(owner, fileId)
        }
    }

    private suspend fun send(report: Report) {
        uncertainWriteMs = report.position
        withContext(Dispatchers.IO) {
            identity.withOwner {
                if (identity.verifiedAccountScope() != deviceAccount) throw TransferOwnerChanged()
                if (api.call("report_playback", "owner" to owner, "id" to fileId,
                        "position_ms" to report.position, "duration_ms" to report.duration) != true) {
                    throw CloudError("invalid_response", appString(R.string.watch_sync_failed))
                }
                deviceAccount?.let { WatchHistory(app).retireLegacyPosition(it, fileId) }
            }
        }
        baselineMs = report.position / 1_000 * 1_000
        hasBaseline = true
        uncertainWriteMs = null
    }

    private fun notifyOnce(message: Int) {
        if (notified != message) Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        notified = message
    }

    private data class Report(val session: WatchReporter, val position: Long, val duration: Long)
    private class Slot {
        var pending: Report? = null
        var availableAt = 0L
        var failures = 0
        var job: Job? = null
        fun retry(report: Report) {
            if (pending == null) pending = report
            val backoff = RETRIES[minOf(failures, RETRIES.lastIndex)]
            availableAt = SystemClock.elapsedRealtime() + backoff
            failures = minOf(failures + 1, RETRIES.lastIndex)
        }
    }

    companion object {
        private const val COOLDOWN_MS = 6_500L
        private val RETRIES = longArrayOf(6_500, 15_000, 30_000, 60_000, 300_000)
        private val slots = mutableMapOf<Pair<String, String>, Slot>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val changed = MutableSharedFlow<String>(extraBufferCapacity = 1)
    }
}
