package com.snaix.pikpak.player

import android.content.Context
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.MediaLibraryStore
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.sync.PersonalRecovery
import com.snaix.pikpak.transfer.DurableDownloads
import org.json.JSONArray
import org.json.JSONObject

internal data class PlaybackMarkKey(val owner: String?, val media: String)

internal data class PlaybackMarks(
    val bookmarks: List<Long> = emptyList(),
    val a: Long? = null,
    val b: Long? = null,
) {
    fun add(position: Long) = copy(bookmarks = (bookmarks + position).distinct().takeLast(64).sorted())
    fun range(duration: Long): PlaybackLoopRange? {
        val start = a ?: return null
        val end = b ?: return null
        return PlaybackLoopRange(start, end).takeIf { it.valid(duration) }
    }
}

internal data class PlaybackLoopRange(val start: Long, val end: Long) {
    fun valid(duration: Long) = start >= 0L && end <= duration && end > start && end - start >= 250L
    operator fun contains(position: Long) = position >= start && position < end
}

/** Persist endpoints and bookmarks. The decision to repeat never carries to a new episode or player. */
internal class PlaybackMarkStore(private val context: Context) {
    private fun name(owner: String?) = owner?.let { "playback-marks-${digestKey(it)}" } ?: "playback-marks-local"
    fun prefs(owner: String?) = context.getSharedPreferences(name(owner), Context.MODE_PRIVATE)

    private fun PlaybackMarkKey.cloud() = owner != null && media.startsWith("cloud:") && media.length > 6
    private fun PlaybackMarkKey.storageKey(): String {
        val hash = digestKey(media)
        return if (cloud()) CLOUD + hash else LOCAL + hash
    }

    /** Older versions hashed both cloud IDs and device URIs into indistinguishable preference keys. */
    fun recognizeCloudFile(owner: String, fileId: String) {
        val hash = digestKey("cloud:$fileId")
        if (prefs(owner).contains(hash) && recognizeCloudHashes(owner, sequenceOf(hash))) {
            PersonalChanges.notify(owner, "playback/marks")
        }
    }

    private fun recognizeCloudHashes(owner: String, hashes: Sequence<String>): Boolean {
        val prefs = prefs(owner)
        return synchronized(prefs) {
            val edit = prefs.edit()
            var changed = false
            for (oldKey in hashes) {
                val old = prefs.getString(oldKey, null) ?: continue
                val newKey = CLOUD + oldKey
                val restored = prefs.getString(newKey, null)
                val merged = if (restored == null) old else {
                    val imported = decode(restored)
                    val installed = runCatching { decode(old) }.getOrNull() ?: continue
                    encode(imported.copy(
                        bookmarks = (installed.bookmarks + imported.bookmarks).distinct().takeLast(64).sorted(),
                        a = if (imported.a == null && imported.b == null) installed.a else imported.a,
                        b = if (imported.a == null && imported.b == null) installed.b else imported.b,
                    )).toString()
                }
                edit.putString(newKey, merged).remove(oldKey).putBoolean(RECOVERY + oldKey, true)
                changed = true
            }
            if (changed) edit.apply()
            changed
        }
    }

    fun recognizeKnownFiles(owner: String) {
        val prefs = prefs(owner)
        if (prefs.contains(LEGACY_SCAN)) return
        val legacy = prefs.all.keys.filterTo(mutableSetOf()) { it.length == 43 }
        if (legacy.isEmpty()) return
        val history = WatchHistory(context)
        val library = MediaLibraryStore(context).read(owner)
        val coreOwner = (context.applicationContext as? DroidApplication)?.accounts?.current?.value
            ?.account?.takeIf { it.dataScope == owner }?.coreOwner
        val ids = sequence {
            for (record in history.cached(coreOwner)) yield(record.fileId)
            yieldAll(history.deviceRecords(owner).keys)
            yieldAll(history.legacyRecords(owner).keys)
            for (download in DurableDownloads(context).offlineCandidates(owner)) yield(download.fileId)
            yieldAll(library.seen)
            yieldAll(library.annotations.keys)
            for (source in library.sources) for (file in source.files.orEmpty()) yield(file.id)
        }
        val matching = ids.distinct().map { digestKey("cloud:$it") }.filter(legacy::contains).toList()
        recognizeCloudHashes(owner, matching.asSequence())
        // Unidentified legacy keys can still be recognized individually when their video opens.
        prefs.edit().putBoolean(LEGACY_SCAN, true).apply()
    }

    /**
     * A remote hash carries no file ID. Keep ambiguous legacy rows accessible to their original
     * local URI, while a later cloud open observes the imported record or its tombstone.
     */
    fun recoverClaimedHashes(owner: String, claims: Set<String>, previouslySynced: Set<String>): PersonalRecovery {
        val prefs = prefs(owner)
        return synchronized(prefs) {
            val editor = prefs.edit()
            val all = prefs.all
            val preferCloud = mutableMapOf<String, JSONObject?>()
            var moved = false
            var refresh = false
            for ((key, value) in all) {
                if (key.startsWith(RECOVERY)) {
                    val hash = key.removePrefix(RECOVERY)
                    if (hash in claims) {
                        // A proved legacy cloud row predates an existing ledger. A local-only
                        // reservation also defers to the drive when there is no ledger yet.
                        if (value == false || hash in previouslySynced) {
                            preferCloud[hash] = (all[CLOUD + hash] as? String)?.let(::JSONObject)
                        }
                        refresh = true
                    }
                    continue
                }
                val hash = key
                if (hash.length != 43 || hash !in claims || value !is String) continue
                if (LOCAL + hash !in all) editor.putString(LOCAL + hash, value)
                if (CLOUD + hash !in all) {
                    editor.putBoolean(RECOVERY + hash, false)
                    preferCloud[hash] = null
                }
                editor.remove(hash)
                moved = true
            }
            if (moved) check(editor.commit()) { "Could not preserve legacy playback marks" }
            PersonalRecovery(moved || refresh, preferCloud)
        }
    }

    private fun decode(source: String): PlaybackMarks {
        val row = JSONObject(source)
        val points = row.getJSONArray("points")
        return PlaybackMarks((0 until points.length()).mapNotNull { points.optLong(it, -1L).takeIf { value -> value >= 0L } },
            row.optLong("a", -1L).takeIf { it >= 0L }, row.optLong("b", -1L).takeIf { it >= 0L })
    }

    private fun encode(value: PlaybackMarks) =
        JSONObject().put("points", JSONArray(value.bookmarks)).put("a", value.a).put("b", value.b)

    fun read(key: PlaybackMarkKey): PlaybackMarks = runCatching {
        if (key.cloud()) recognizeCloudFile(checkNotNull(key.owner), key.media.removePrefix("cloud:"))
        val prefs = prefs(key.owner)
        val stored = prefs.getString(key.storageKey(), null) ?: prefs.getString(digestKey(key.media), null)
        decode(stored ?: return PlaybackMarks())
    }.getOrDefault(PlaybackMarks())

    fun save(key: PlaybackMarkKey, value: PlaybackMarks) {
        val prefs = prefs(key.owner)
        synchronized(prefs) {
            val id = key.storageKey()
            val hash = digestKey(key.media)
            val edit = prefs.edit().remove(hash)
            if (key.cloud()) edit.remove(RECOVERY + hash)
            if (value == PlaybackMarks()) edit.remove(id) else edit.putString(id, encode(value).toString())
            edit.apply()
        }
        if (key.cloud()) PersonalChanges.notify(checkNotNull(key.owner), "playback/marks")
    }

    fun forget(owner: String) = prefs(owner).let { synchronized(it) { it.edit().clear().apply() } }

    companion object {
        const val CLOUD = "cloud:"
        private const val LOCAL = "local:"
        private const val RECOVERY = "legacy-origin:"
        private const val LEGACY_SCAN = "legacy-cloud-scan"
    }
}

internal class PlaybackLoop {
    var range: PlaybackLoopRange? = null
        private set
    private var expected: Long? = null

    fun start(value: PlaybackLoopRange, position: Long): Long? {
        range = value
        expected = value.start.takeUnless { position in value }
        return expected
    }

    fun stop() { range = null; expected = null }

    fun sourceChanged() { expected = null }

    fun userSeek(position: Long): Boolean {
        if (expected == position) {
            expected = null
            return false
        }
        expected = null
        if (range?.let { position !in it } == true) stop()
        return true
    }

    fun repeat(position: Long, duration: Long): Long? {
        val active = range ?: return null
        if (!active.valid(duration)) { if (duration > 0L) stop(); return null }
        if (position < active.end || expected != null) return null
        expected = active.start
        return active.start
    }
}
