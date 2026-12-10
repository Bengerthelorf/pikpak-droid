package com.snaix.pikpak.transfer

import android.net.Uri
import android.util.AtomicFile
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.settings.appString
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Each occurrence in the snapped tree has its own destination record and Core staging path. */
internal class TreeDownloadJournal(private val root: File) {
    enum class Phase { Creating, Open, Writing, Completed }
    data class Entry(val phase: Phase, val uri: Uri? = null, val bytes: Long = 0, val fileId: String? = null, val name: String? = null)

    fun item(parent: String, index: Int): String =
        MessageDigest.getInstance("SHA-256").digest("$parent/$index".toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun stage(item: String) = File(directory(item), "data")

    fun read(item: String): Entry? = readAtomic(File(directory(item), "target.json"))?.let(::decodeEntry)

    fun write(item: String, entry: Entry) {
        writeAtomic(File(directory(item), "target.json"), JSONObject()
            .put("phase", entry.phase.name).put("uri", entry.uri?.toString())
            .put("bytes", entry.bytes).put("fileId", entry.fileId).put("name", entry.name))
    }

    fun children(item: String, list: () -> List<CloudFile>): List<CloudFile> {
        val path = File(directory(item), "children.json")
        readAtomic(path)?.let { return decodeTransferFiles(it.getJSONArray("files")) }
        val snapshot = list()
        writeAtomic(path, JSONObject().put("files", encodeTransferFiles(snapshot)))
        return snapshot
    }

    fun entries(): List<Entry> = root.listFiles().orEmpty()
        .filter { ITEM.matches(it.name) }.mapNotNull { read(it.name) }

    fun completed(): List<TransferOutput> = entries().mapNotNull {
        if (it.phase == Phase.Completed && it.fileId != null && it.uri != null) TransferOutput(it.fileId, it.uri, it.bytes) else null
    }

    fun clearStage(item: String) {
        val stage = stage(item)
        stage.delete()
        File(stage.parentFile, "data.part").delete()
    }

    fun partialBytes(): Long = root.listFiles().orEmpty()
        .filter { ITEM.matches(it.name) }
        .maxOfOrNull { maxOf(File(it, "data").length(), File(it, "data.part").length()) } ?: 0

    fun clearStages() {
        root.listFiles().orEmpty().filter { ITEM.matches(it.name) }.forEach { clearStage(it.name) }
    }

    private fun directory(item: String): File {
        require(ITEM.matches(item))
        return File(root, item)
    }

    private fun decodeEntry(json: JSONObject) = Entry(
        Phase.valueOf(json.getString("phase")), json.stringOrNull("uri")?.let(Uri::parse),
        json.getLong("bytes"), json.stringOrNull("fileId"), json.stringOrNull("name"),
    )

    private companion object {
        val ITEM = Regex("[0-9a-f]{64}")
    }
}

internal fun encodeTransferFiles(files: List<CloudFile>): JSONArray = JSONArray().apply {
    files.forEach { file ->
        put(JSONObject().put("id", file.id).put("name", file.name).put("folder", file.folder)
            .put("bytes", file.bytes).put("size", file.fileSize?.toString()))
    }
}

internal fun decodeTransferFiles(array: JSONArray): List<CloudFile> = array.objects().map { json ->
    CloudFile(json.getString("id"), json.getString("name"), json.getBoolean("folder"), json.getLong("bytes"),
        fileSize = json.stringOrNull("size")?.toULong())
}

internal fun readAtomic(path: File): JSONObject? = try {
    JSONObject(AtomicFile(path).readFully().toString(Charsets.UTF_8))
} catch (_: FileNotFoundException) {
    null
}

internal fun writeAtomic(path: File, json: JSONObject) {
    val file = AtomicFile(path)
    val output = file.startWrite()
    try {
        output.write(json.toString().toByteArray(Charsets.UTF_8))
        file.finishWrite(output)
    } catch (error: Exception) {
        file.failWrite(output)
        throw error
    }
    check(readAtomic(path)?.toString() == json.toString()) { appString(R.string.model_download_record_failed) }
}
