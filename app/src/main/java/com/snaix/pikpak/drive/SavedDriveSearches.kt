package com.snaix.pikpak.drive

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class SavedDriveSearch(
    val name: String,
    val term: String,
    val scope: DriveSearchScope,
    val filters: DriveSearchFilters,
    val id: String = UUID.randomUUID().toString(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("term", term).put("scope", scope.name)
        .put("filters", filters.toJson()).put("folder_name", filters.scope?.name)

    companion object {
        fun fromJson(row: JSONObject): SavedDriveSearch {
            val filters = row.getJSONObject("filters")
            val types = filters.getJSONArray("types")
            return SavedDriveSearch(
                name = row.getString("name"),
                term = row.getString("term"),
                scope = DriveSearchScope.valueOf(row.getString("scope")),
                filters = DriveSearchFilters(
                    types = (0 until types.length()).mapTo(mutableSetOf()) { FileCategory.valueOf(types.getString(it)) },
                    directoriesOnly = filters.getBoolean("directories_only"),
                    minBytes = filters.stringOrNull("min_bytes")?.toULong(),
                    maxBytes = filters.stringOrNull("max_bytes")?.toULong(),
                    time = filters.optJSONObject("time")?.let { time ->
                        DriveSearchTimeRange(
                            DriveSearchTimeField.valueOf(time.getString("field")),
                            time.stringOrNull("from")?.let(Instant::parse),
                            time.stringOrNull("through")?.let(Instant::parse),
                        )
                    },
                    scope = filters.optJSONObject("scope")?.let { directory ->
                        DriveSearchDirectory(directory.getString("parent"), directory.getBoolean("recursive"),
                            row.stringOrNull("folder_name"))
                    },
                ),
                id = row.getString("id"),
            )
        }
    }
}

internal class SavedDriveSearches(private val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "saved-drive-searches-v1"))

    private fun file(owner: String) = AtomicFile(File(directory, digestKey(owner) + ".json"))

    fun load(owner: String): List<SavedDriveSearch> = synchronized(lock) { read(owner) }

    fun save(owner: String, search: SavedDriveSearch) = synchronized(lock) {
        write(owner, listOf(search) + read(owner).filterNot { it.id == search.id })
    }

    fun remove(owner: String, id: String) = synchronized(lock) {
        val before = read(owner)
        val after = before.filterNot { it.id == id }
        if (after != before) write(owner, after)
    }

    fun clear(owner: String) = synchronized(lock) { file(owner).delete() }

    private fun read(owner: String): List<SavedDriveSearch> {
        val data = try {
            file(owner).readFully()
        } catch (_: FileNotFoundException) {
            return emptyList()
        }
        val root = JSONObject(data.toString(Charsets.UTF_8))
        check(root.getString("owner") == owner)
        return root.getJSONArray("searches").objects().map(SavedDriveSearch::fromJson)
    }

    private fun write(owner: String, items: List<SavedDriveSearch>) {
        val data = JSONObject().put("owner", owner).put("searches", JSONArray(items.map(SavedDriveSearch::toJson)))
        val stored = file(owner)
        val stream = stored.startWrite()
        try {
            stream.write(data.toString().toByteArray(Charsets.UTF_8))
            stored.finishWrite(stream)
        } catch (error: Exception) {
            stored.failWrite(stream)
            throw error
        }
    }

    private companion object {
        val lock = Any()
    }
}
