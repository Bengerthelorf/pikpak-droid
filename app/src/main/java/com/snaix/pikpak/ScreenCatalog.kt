package com.snaix.pikpak

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal data class ScreenWorkKey(val title: String, val year: Int?, val partition: String)
internal data class ScreenKey(val work: ScreenWorkKey, val part: ScreenPart)

internal data class ScreenBinding(val title: String, val year: Int?, val part: ScreenPart, val partition: String) {
    val key get() = ScreenKey(ScreenWorkKey(screenTitleKey(title), year, partition), part)
}

internal data class ScreenMedia(
    val file: CloudFile,
    val parsed: ScreenTitle,
    val manual: ScreenBinding?,
) {
    val suggested: ScreenBinding?
        get() = parsed.part?.let { part ->
            candidate(partition(file.parentId, file.id), part)
        }
    val binding get() = manual ?: suggested?.takeIf {
        parsed.confident && file.parentId != null && it.key.work.title.isNotBlank()
    }

    fun candidate(partition: String, part: ScreenPart) = ScreenBinding(parsed.title, parsed.year, part, partition)

    companion object {
        fun partition(parent: String?, fileId: String) = if (parent == null) "file:$fileId" else "directory:$parent"
    }
}

/** Accepts the current listing or other caller-supplied, account-scoped files. */
internal class ScreenCatalog(files: List<CloudFile>, overrides: Map<String, ScreenBinding>) {
    val media: List<ScreenMedia> = files.asSequence().filter { it.category == FileCategory.Video }
        .distinctBy(CloudFile::id).map { ScreenMedia(it, parseScreenTitle(it.name), overrides[it.id]) }.toList()
    private val byId = media.associateBy { it.file.id }
    private val groups = media.mapNotNull { item -> item.binding?.key?.let { it to item } }
        .groupBy({ it.first }, { it.second })

    fun item(fileId: String): ScreenMedia? = byId[fileId]

    fun versions(item: ScreenMedia): List<ScreenMedia> = item.binding?.key?.let(groups::get) ?: listOf(item)

    fun candidates(item: ScreenMedia, term: String = ""): List<ScreenMedia> {
        val query = screenTitleKey(term)
        val current = item.binding?.key
        val title = current?.work?.title ?: screenTitleKey(item.parsed.title)
        return media.asSequence().filter {
            val key = it.binding?.key
            val candidateTitle = key?.work?.title ?: screenTitleKey(it.parsed.title)
            (key == null || key != current) && it.file.id != item.file.id &&
                if (query.isEmpty()) candidateTitle == title else {
                    candidateTitle.contains(query) || screenTitleKey(it.file.name).contains(query)
                }
        }.sortedByDescending { it.binding?.key?.part == (current?.part ?: item.parsed.part) }.toList()
    }
}

internal class ScreenBindings(context: Context) {
    private val directory = File(context.noBackupFilesDir, "screen-bindings")

    private fun file(owner: String) = AtomicFile(File(directory, "${digestKey("screen-bindings", owner)}.json"))

    fun read(owner: String): Map<String, ScreenBinding> = synchronized(lock) {
        val source = try {
            JSONObject(file(owner).readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            return@synchronized emptyMap()
        }
        check(source.getInt("version") == 1 && source.getString("owner") == owner)
        val values = source.getJSONObject("bindings")
        values.keys().asSequence().associateWith { id ->
            val value = values.getJSONObject(id)
            val part = ScreenPart(ScreenKind.valueOf(value.getString("kind")), value.number("season"),
                value.number("episode"), value.number("last"))
            ScreenBinding(value.getString("title"), value.number("year"), part, value.getString("partition"))
        }
    }

    fun update(owner: String, edits: Map<String, ScreenChange>): Boolean = synchronized(lock) {
        val existing = read(owner)
        if (edits.any { (id, edit) -> existing[id] != edit.expected }) return@synchronized false
        val result = existing.toMutableMap()
        for ((id, edit) in edits) {
            val next = edit.binding
            if (next == null) result.remove(id) else result[id] = next
        }
        if (result == existing) return@synchronized true
        val entries = JSONObject()
        result.forEach { (id, binding) ->
            entries.put(id, JSONObject().put("title", binding.title).put("year", binding.year)
                .put("partition", binding.partition).put("kind", binding.part.kind.name)
                .put("season", binding.part.season).put("episode", binding.part.episode)
                .put("last", binding.part.lastEpisode))
        }
        writeAtomic(file(owner).baseFile, JSONObject().put("version", 1).put("owner", owner).put("bindings", entries))
        true
    }

    fun clear(owner: String) = synchronized(lock) { file(owner).delete() }

    companion object {
        private val lock = Any()
        private fun JSONObject.number(key: String) = if (isNull(key)) null else getInt(key)
    }
}

internal data class ScreenChange(val expected: ScreenBinding?, val binding: ScreenBinding?)

internal data class ScreenFileDetails(
    val width: Int?,
    val height: Int?,
    val codec: String?,
    val audioCodec: String? = null,
    val durationSeconds: Double? = null,
) {
    companion object {
        fun from(response: JSONObject): ScreenFileDetails? {
            val original = response.optJSONArray("medias").objects()
                .filter { it.opt("is_origin") == true }.singleOrNull()?.optJSONObject("video") ?: return null
            val width = original.optInt("width").takeIf { it > 0 }
            val height = original.optInt("height").takeIf { it > 0 }
            val codec = original.stringOrNull("video_codec")?.takeIf(String::isNotBlank)
            val audio = original.stringOrNull("audio_codec")
            val duration = original.optDouble("duration").takeIf { it.isFinite() && it > 0 }
            return ScreenFileDetails(width, height, codec, audio, duration)
                .takeIf { width != null || height != null || codec != null || audio != null || duration != null }
        }
    }
}
