package com.snaix.pikpak.drive

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.preview.digestKey
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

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

    // Only a changed listing inside a previously scanned tree invalidates the library.
    // Signed preview URLs rotate even when the actual files have not changed.
    private fun signature(files: List<CloudFile>?) = files?.sumOf {
        when {
            it.folder -> it.id.hashCode().toLong()
            it.category == FileCategory.Video -> listOf(it.id,it.name,it.fileSize,it.created,it.modified).hashCode().toLong()
            else -> 0L
        }
    }

    fun trackIndexedFolder(owner: String, parent: String, folders: List<String>, videos: List<CloudFile>) {
        val value = folders.sumOf { it.hashCode().toLong() } + checkNotNull(signature(videos))
        synchronized(tracked) { tracked[owner to parent] = value }
    }

    fun trackLibraryFolder(owner: String, parent: String, files: List<CloudFile>?) {
        synchronized(tracked) { tracked[owner to parent] = signature(files) }
    }

    fun libraryRevision(owner: String) = indexRefreshes.getLong(digestKey(owner), 0L) to
        synchronized(tracked) { changes[owner] ?: 0L }

    // A confirmed Core listing supersedes older copies. Keep the ticket fence even after
    // unlinking, so an out-of-order network reply cannot recreate an obsolete overlay.
    private fun retire(file: File, before: Long): Boolean = synchronized(lockFor(file)) {
        if (!file.exists()) return@synchronized false
        val atomic = AtomicFile(file)
        val header = try {
            atomic.openRead().bufferedReader().use { JSONArray(it.readLine() ?: return@synchronized false) }
        } catch (_: IOException) { return@synchronized false }
        catch (_: JSONException) { return@synchronized false }
        if (header.optLong(3) >= before || header.optInt(2,-1) < 0) return@synchronized false
        if (header.optString(0) == process) retired[file] = header.optLong(1)
        atomic.delete()
        true
    }

    fun retireOlder(owner: String, parent: String) {
        val before = indexRefreshes.getLong(digestKey(owner),0L)
        if (before > 0) retire(snapshot(owner,parent,false),before)
    }

    // One local, paged upgrade pass for pre-index JSONL files. Filenames are account hashes,
    // so only remove paths proven to belong to this account and present in the pinned index.
    suspend fun compactLegacy(owner: String, api: Gateway) {
        val marker = "compacted-" + digestKey(owner)
        if (indexRefreshes.getBoolean(marker,false) || indexRefreshes.getLong(digestKey(owner),0L) == 0L ||
            !api.supportsMediaIndex) return
        val cutoff = indexRefreshes.getLong(digestKey(owner),0L)
        var revision: String? = null
        var after: String? = null
        do {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val page = api.call("drive_media_index_snapshot","folder_id" to "","revision" to revision,
                "after" to after,"limit" to 500) as? JSONObject ?: return
            if (page.optString("state") != "ready") return
            val pinned = page.stringOrNull("revision") ?: return
            if (revision != null && pinned != revision) return
            revision = pinned
            for (entry in page.getJSONArray("entries").objects()) {
                if (entry.optString("kind").endsWith("folder",true)) retire(snapshot(owner,entry.getString("id"),false),cutoff)
            }
            after = page.stringOrNull("next_after")
        } while (after != null)
        retire(snapshot(owner,"",false),cutoff)
        indexRefreshes.edit().putBoolean(marker,true).apply()
    }

    /** A successful folder visit takes precedence until a newer native index refresh. */
    fun retireEquivalent(owner: String, parent: String, indexed: List<CloudFile>): Boolean {
        val file = snapshot(owner,parent,false)
        return synchronized(lockFor(file)) {
            val saved = readAfterIndex(owner,parent) ?: return@synchronized true
            if (saved.size != indexed.size || saved.toSet() != indexed.toSet()) return@synchronized false
            retire(file,Long.MAX_VALUE)
        }
    }

    fun readAfterIndex(owner: String, parent: String): List<CloudFile>? =
        read(owner, parent, minStartedAt = indexRefreshes.getLong(digestKey(owner), 1L))

    fun read(owner: String, parent: String, favorites: Boolean = false): List<CloudFile>? =
        read(owner, parent, favorites, minStartedAt = 0)

    private fun read(owner: String, parent: String, favorites: Boolean = false, minStartedAt: Long): List<CloudFile>? {
        if (owner.isBlank()) return null
        val path = snapshot(owner,parent,favorites)
        if (!path.exists() && !File(path.path + ".bak").exists()) return null
        val files = mutableListOf<CloudFile>()
        val valid = readRows(path, touch = true, minStartedAt = minStartedAt) { record, bytes ->
            files += CloudFile.from(record).copy(bytes = bytes)
        }
        return if (valid) files else null
    }

    fun visitCachedFolderIds(owner: String, parent: String, favorites: Boolean = false, visit: (String) -> Unit) {
        readRows(snapshot(owner, parent, favorites), touch = false) { row, _ ->
            if (row.optString("kind").endsWith("folder", ignoreCase = true)) visit(row.getString("id"))
        }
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
    fun cachedParentPath(owner: String, file: CloudFile, fallback: ((String) -> List<CloudFile>?)? = null, checkpoint: () -> Unit): List<Folder>? {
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
            if (!valid) {
                val rows = fallback?.invoke(parent) ?: continue
                found = rows.any { it.id == file.id }
                children.clear()
                rows.filter(CloudFile::folder).mapTo(children) { Folder(it.id,it.name) }
            }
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
                if ((retired[file] ?: 0L) > ticket.sequence || hasNewerSnapshot(atomic, ticket.sequence)) return false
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
                    retired.remove(file)
                    if (!favorites) synchronized(tracked) {
                        val key = owner to parent
                        if (key in tracked) {
                            val next = signature(files)
                            if (tracked.put(key, next) != next) changes[owner] = (changes[owner] ?: 0L) + 1
                        }
                    }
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
        private val retired = java.util.concurrent.ConcurrentHashMap<File,Long>()
        private val tracked = mutableMapOf<Pair<String, String>, Long?>()
        private val changes = mutableMapOf<String, Long>()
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
