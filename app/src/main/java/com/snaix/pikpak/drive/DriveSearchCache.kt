package com.snaix.pikpak.drive

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.preview.digestKey
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.PriorityQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal const val DRIVE_SEARCH_VISIBLE_LIMIT = 300
internal const val DRIVE_SEARCH_FRESH_MS = 15 * 60_000L

internal data class DriveSearchMatches(val files: List<CloudFile>, val count: Int, val hasNext: Boolean)

internal class DriveSearchMatcher(private val term: String, options: DrivePresentation, private val after: CloudFile? = null) {
    private val order = options.fileOrder()
    private val top = PriorityQueue(DRIVE_SEARCH_VISIBLE_LIMIT, order.reversed())
    private var count = 0
    private var afterCount = 0

    fun accept(file: CloudFile) {
        if (!file.name.contains(term, ignoreCase = true)) return
        count++
        if (after != null && order.compare(file, after) <= 0) return
        afterCount++
        if (top.size < DRIVE_SEARCH_VISIBLE_LIMIT) top.add(file)
        else if (order.compare(file, top.peek()) < 0) {
            top.remove()
            top.add(file)
        }
    }

    fun matches() = DriveSearchMatches(top.sortedWith(order), count, hasNext = afterCount > top.size)
}

internal enum class DriveSearchTimeField { Created, Modified }

internal data class DriveSearchTimeRange(
    val field: DriveSearchTimeField,
    val from: Instant? = null,
    val through: Instant? = null,
) {
    init {
        require(from != null || through != null)
        require(from == null || through == null || from <= through)
    }

    fun toJson(): JSONObject = JSONObject().put("field", field.name)
        .put("from", from?.toString()).put("through", through?.toString())
}

internal data class DriveSearchDirectory(val parent: String, val recursive: Boolean = false, val name: String? = null) {
    fun toJson(): JSONObject = JSONObject().put("parent", parent).put("recursive", recursive)
}

internal data class DriveSearchFilters(
    val types: Set<FileCategory> = emptySet(),
    val directoriesOnly: Boolean = false,
    val minBytes: ULong? = null,
    val maxBytes: ULong? = null,
    val time: DriveSearchTimeRange? = null,
    val scope: DriveSearchDirectory? = null,
) {
    init {
        require(minBytes == null || maxBytes == null || minBytes <= maxBytes)
    }

    val isActive: Boolean
        get() = types.isNotEmpty() || directoriesOnly || minBytes != null || maxBytes != null || time != null || scope != null

    fun toJson(): JSONObject = JSONObject().put("types", JSONArray(types.map { it.name }))
        .put("directories_only", directoriesOnly)
        .put("min_bytes", minBytes?.toString()).put("max_bytes", maxBytes?.toString())
        .put("time", time?.toJson()).put("scope", scope?.toJson())
}

internal data class DriveSearchCachedMatches(
    val time: Long,
    val matches: DriveSearchMatches,
    val snapshot: String? = null,
    val snapshotChanged: Boolean = false,
)

private val searchSnapshotPattern = Regex("[0-9a-f]{32}")

/** A native search page uses the same row and sort cursor for forwards and backwards navigation. */
internal fun Gateway.readIndexedMatches(term: String, options: DrivePresentation, after: CloudFile?,
    folderStats: Boolean, filters: DriveSearchFilters? = null, snapshot: String? = null,
    limit: Int = DRIVE_SEARCH_VISIBLE_LIMIT): DriveSearchCachedMatches? {
    require(limit in 1..DRIVE_SEARCH_VISIBLE_LIMIT)
    val cursor = after?.listingJson()?.apply {
        put("kind", if (after.folder) "Folder" else "File")
        (after.folderStats as? FolderStats.Complete)?.let { stats ->
            put("folder_stats", JSONObject().put("bytes", stats.bytes.toString())
                .put("modified_at", stats.modifiedAt?.toString()).put("is_empty", stats.isEmpty))
        }
    }
    val args = arrayOf("query" to term, "sort" to options.sort.name,
        "descending" to options.descending, "folder_stats" to folderStats,
        "limit" to limit, "after" to cursor)
    val response = if (filters == null) call("drive_search_cached", *args)
    else {
        check(supportsFilteredDriveSearch)
        check(after == null || snapshot != null)
        call("drive_search_filtered", *args, "filters" to filters.toJson(), "snapshot" to snapshot)
    }
    if (response == null) return null
    val page = response as? JSONObject ?: throw JSONException("Invalid indexed search page")
    val rows = page.getJSONArray("files")
    val count = page.getInt("count")
    val more = page.getBoolean("has_next")
    check(rows.length() <= limit && count >= rows.length() && (!more || rows.length() > 0))
    val files = (0 until rows.length()).map { index ->
        val row = rows.getJSONObject(index)
        CloudFile.from(row).copy(folderStats = row.optJSONObject("folder_stats")?.let(FolderStats.Complete::from))
    }
    val checked = Math.multiplyExact(page.getLong("checked_at"), 1000L)
    val matches = DriveSearchMatches(files, count, more)
    if (filters == null) return DriveSearchCachedMatches(checked, matches)
    val token = page.getString("snapshot")
    val changed = page.getBoolean("snapshot_changed")
    check(searchSnapshotPattern.matches(token) && changed == (snapshot != null && snapshot != token))
    return DriveSearchCachedMatches(checked, matches, token, changed)
}

/** A complete whole-drive snapshot per account. The previous snapshot survives partial writes. */
internal class DriveSearchCache(private val file: File) {
    constructor(context: Context) : this(File(context.cacheDir, "drive-search-v1.jsonl"))

    private val legacy = AtomicFile(file)
    private val directory = File(file.parentFile, "${file.name}.accounts")
    private fun snapshot(owner: String) = AtomicFile(File(directory, digestKey(owner) + ".jsonl"))

    fun read(owner: String, term: String, options: DrivePresentation, after: CloudFile?, checkpoint: () -> Unit): DriveSearchCachedMatches? {
        val matching = DriveSearchMatcher(term, options, after)
        val time = visitRows(owner, checkpoint) { record ->
            if (record.getString("name").contains(term, ignoreCase = true)) {
                matching.accept(CloudFile.from(record).copy(bytes = record.getLong("bytes")))
            }
        } ?: return null
        return DriveSearchCachedMatches(time, matching.matches())
    }

    /** Visits the complete snapshot for an account, including rows with no search term. */
    fun visitRows(owner: String, checkpoint: () -> Unit, visit: (JSONObject) -> Unit): Long? {
        val stream = synchronized(lock) {
            try {
                snapshot(owner).openRead()
            } catch (_: IOException) {
                try { legacy.openRead() } catch (_: IOException) { return null }
            }
        }
        return try {
            stream.bufferedReader().use { reader ->
                val header = JSONArray(reader.readLine() ?: return null)
                if (header.getString(0) != owner) return null
                val time = header.getLong(1)
                val count = header.getInt(2)
                if (count < 0) return null
                repeat(count) {
                    checkpoint()
                    visit(JSONObject(reader.readLine() ?: return null))
                }
                if (reader.readLine() != null) return null
                time
            }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    fun write(owner: String, rows: JSONArray, time: Long, revision: Long, checkpoint: () -> Unit): Boolean = synchronized(lock) {
        if (changes.value != revision) return@synchronized false
        val stored = snapshot(owner)
        val stream = try { stored.startWrite() } catch (_: IOException) { return@synchronized false }
        val header = JSONArray().put(owner).put(time).put(rows.length()).toString()
        try {
            val writer = stream.bufferedWriter()
            writer.appendLine(header)
            for (index in 0 until rows.length()) {
                checkpoint()
                val record = CloudFile.from(rows.getJSONObject(index)).listingJson().toString()
                writer.appendLine(record)
            }
            checkpoint()
            writer.flush()
            stored.finishWrite(stream)
        } catch (_: IOException) {
            stored.failWrite(stream)
            return@synchronized false
        } catch (error: Exception) {
            stored.failWrite(stream)
            throw error
        }
        // AtomicFile may log a failed rename without throwing.
        try {
            stored.openRead().bufferedReader().use { it.readLine() == header }
        } catch (_: IOException) {
            false
        }
    }

    fun clearAccountIndex(api: Gateway, hasOwner: Boolean, owner: String? = null) {
        try {
            if (api.supportsDriveSearch) api.call("drive_search_clear")
        } catch (error: CloudError) {
            if (error.code != "index_unavailable" && (hasOwner || error.code != "auth")) throw error
        }
        clear(owner)
    }

    fun clear(owner: String? = null) = synchronized(lock) {
        val matchesOwner = owner == null || try {
            legacy.openRead().bufferedReader().use { JSONArray(it.readLine()).getString(0) == owner }
        } catch (_: Exception) {
            false
        }
        if (owner == null) directory.deleteRecursively() else snapshot(owner).delete()
        if (matchesOwner) legacy.delete()
        changes.value++
    }

    companion object {
        private val lock = Any()
        private val changes = MutableStateFlow(0L)
        val cleared = changes.asStateFlow()
    }
}
