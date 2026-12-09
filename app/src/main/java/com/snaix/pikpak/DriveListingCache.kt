package com.snaix.pikpak

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal data class CachedSearchDirectory(val folders: List<String>, val matches: List<CloudFile>)

/** Complete child listings only. A missing snapshot differs from a known empty folder. */
internal class DriveListingCache(context: Context) {
    private val directory = File(context.cacheDir, "drive-listings-v1")
    private val indexRefreshes = context.getSharedPreferences("drive-listing-index", Context.MODE_PRIVATE)

    data class ReadTicket(val sequence: Long, val startedAt: Long)

    fun beginRead() = ReadTicket(sequence.incrementAndGet(), System.currentTimeMillis())

    fun indexRefreshed(owner: String, startedAt: Long) = synchronized(indexRefreshLock) {
        val key = digestKey(owner)
        if (startedAt > indexRefreshes.getLong(key, 0)) indexRefreshes.edit().putLong(key, startedAt).apply()
    }

    /** A successful folder visit takes precedence until a newer native index refresh. */
    fun readAfterIndex(owner: String, parent: String): List<CloudFile>? =
        read(owner, parent, minStartedAt = indexRefreshes.getLong(digestKey(owner), 1L))

    fun read(owner: String, parent: String, favorites: Boolean = false): List<CloudFile>? =
        read(owner, parent, favorites, minStartedAt = 0)

    private fun read(owner: String, parent: String, favorites: Boolean = false, minStartedAt: Long): List<CloudFile>? {
        if (owner.isBlank()) return null
        val files = mutableListOf<CloudFile>()
        val valid = readRows(snapshot(owner, parent, favorites), touch = true, minStartedAt = minStartedAt) { record, bytes ->
            files += CloudFile.from(record).copy(bytes = bytes)
        }
        return if (valid) files else null
    }

    fun searchDirectory(owner: String, parent: String, term: String, checkpoint: () -> Unit): CachedSearchDirectory? {
        if (owner.isBlank()) return null
        checkpoint()
        val folders = mutableListOf<String>()
        val matches = mutableListOf<CloudFile>()
        val valid = readRows(snapshot(owner, parent, favorites = false), touch = false) { record, bytes ->
            checkpoint()
            val id = record.getString("id")
            if (record.optString("kind").endsWith("folder", ignoreCase = true)) folders += id
            if (record.getString("name").contains(term, ignoreCase = true)) {
                matches += CloudFile.from(record).copy(bytes = bytes)
            }
        }
        return if (valid) CachedSearchDirectory(folders, matches) else null
    }

    /** An offline route must connect all the way to this account's drive root. */
    fun cachedParentPath(owner: String, file: CloudFile, checkpoint: () -> Unit): List<Folder>? {
        val pending = ArrayDeque<String>()
        val folders = mutableMapOf<String, Pair<String, Folder>>()
        fun path(id: String): List<Folder> = generateSequence(id) { folders[it]?.first }
            .mapNotNull { folders[it]?.second }.toList().asReversed()
        pending.add("")
        while (pending.isNotEmpty()) {
            checkpoint()
            val parent = pending.removeFirst()
            var found = false
            val children = mutableListOf<Folder>()
            val valid = readRows(snapshot(owner, parent, favorites = false), touch = false) { row, _ ->
                checkpoint()
                val id = row.getString("id")
                if (id == file.id) found = true
                else if (id.isNotEmpty() && row.optString("kind").endsWith("folder", ignoreCase = true)) {
                    children += Folder(id, row.getString("name"))
                }
            }
            if (!valid) continue
            if (found) return path(parent)
            for (folder in children) {
                if (folder.id !in folders) {
                    folders[folder.id] = parent to folder
                    pending.add(folder.id)
                }
            }
        }
        return file.parentId?.takeIf { it.isEmpty() || it in folders }?.let(::path)
    }

    private inline fun readRows(file: File, touch: Boolean, minStartedAt: Long = 0, visit: (JSONObject, Long) -> Unit): Boolean =
        synchronized(lockFor(file)) {
            try {
                AtomicFile(file).openRead().bufferedReader().use { reader ->
                    val header = JSONArray(reader.readLine() ?: throw EOFException())
                    if (header.optLong(3) < minStartedAt) return@synchronized false
                    val count = header.getInt(2)
                    if (count < 0) throw IOException("Invalid cached listing length")
                    repeat(count) {
                        val record = JSONObject(reader.readLine() ?: throw EOFException())
                        visit(record, record.getLong("bytes"))
                    }
                    if (reader.readLine() != null) throw IOException("Invalid cached listing length")
                    if (touch) file.setLastModified(System.currentTimeMillis())
                    true
                }
            } catch (_: IOException) {
                false
            } catch (_: JSONException) {
                false
            }
        }

    /** ticket is taken when the remote request starts, so a slow warmup cannot roll back a newer listing. */
    fun write(owner: String, parent: String, files: List<CloudFile>?, ticket: ReadTicket, favorites: Boolean = false): Boolean {
        if (owner.isBlank()) return false
        val file = snapshot(owner, parent, favorites)
        synchronized(lockFor(file)) {
            val atomic = AtomicFile(file)
            try {
                if (hasNewerSnapshot(atomic, ticket.sequence)) return false
                val out = atomic.startWrite()
                try {
                    // One JSON record per line avoids constructing a second in-memory copy of a large directory.
                    val writer = out.bufferedWriter()
                    // A tombstone also prevents an older in-flight fetch from restoring invalidated rows.
                    writer.appendLine(JSONArray().put(process).put(ticket.sequence).put(files?.size ?: -1).put(ticket.startedAt).toString())
                    for (entry in files.orEmpty()) {
                        writer.appendLine(entry.listingJson().toString())
                    }
                    writer.flush()
                    atomic.finishWrite(out)
                    return true
                } catch (failure: Exception) {
                    atomic.failWrite(out)
                    throw failure
                }
            } catch (_: IOException) {
                return false
            }
        }
    }

    private fun hasNewerSnapshot(atomic: AtomicFile, ticket: Long): Boolean = try {
        atomic.openRead().bufferedReader().use { reader ->
            val header = JSONArray(reader.readLine() ?: throw EOFException())
            header.getString(0) == process && header.getLong(1) > ticket
        }
    } catch (_: IOException) {
        false
    } catch (_: JSONException) {
        false
    }

    private fun snapshot(owner: String, parent: String, favorites: Boolean): File =
        File(directory, digestKey(owner, if (favorites) "favorites" else "files", parent) + ".jsonl")

    companion object {
        private val sequence = AtomicLong()
        private val process = UUID.randomUUID().toString()
        private val indexRefreshLock = Any()
        private val locks = Array(16) { Any() }
        private fun lockFor(file: File) = locks[(file.hashCode() and Int.MAX_VALUE) % locks.size]
    }
}

internal fun Gateway.syncDriveIndex(
    cache: DriveListingCache,
    owner: String?,
    scan: String,
    reportUnavailable: Boolean,
) {
    val startedAt = System.currentTimeMillis()
    call("folder_index_sync", "scan" to scan, "report_unavailable" to reportUnavailable)
    if (owner != null && supportsCachedDriveListing) cache.indexRefreshed(owner, startedAt)
}

internal fun CloudFile.listingJson(): JSONObject = JSONObject().put("id", id).put("name", name)
    .put("kind", if (folder) "folder" else "file").put("bytes", bytes).put("size", fileSize?.toString())
    .put("created_time", created).put("modified_time", modified).put("starred", starred)
    .put("thumbnail_link", thumbnail?.toString())
    .put("parent_id", parentId)
