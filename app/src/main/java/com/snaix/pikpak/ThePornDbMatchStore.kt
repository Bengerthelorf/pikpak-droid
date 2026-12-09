package com.snaix.pikpak

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

internal data class ThePornDbLibraryCache(
    val matches: Map<String, ThePornDbMatch> = emptyMap(),
    val nsfwBindings: Map<String, LibraryNsfwBinding> = emptyMap(),
)

internal class ThePornDbMatchStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "theporndb/matches")
    private fun folder(owner: String) = File(root, digestKey(owner))
    private fun file(owner: String, fileId: String) = File(folder(owner), "${digestKey(fileId)}.json")
    private fun record(file: File) = runCatching { JSONObject(AtomicFile(file).readFully().decodeToString()) }.getOrNull()

    fun nsfwBinding(owner: String, fileId: String): LibraryNsfwBinding? = synchronized(lock) {
        record(file(owner, fileId))?.let(::nsfwBinding)
    }

    private fun nsfwBinding(record: JSONObject): LibraryNsfwBinding? =
        metaTubeNumber(record.optString("number"))?.let { LibraryNsfwBinding(it, automatic = true) }

    fun read(owner: String, fileIds: Sequence<String>, includeMetadata: Boolean): ThePornDbLibraryCache = synchronized(lock) {
        val rows = folder(owner).list()?.toHashSet().orEmpty()
        if (rows.isEmpty()) return@synchronized ThePornDbLibraryCache()
        val matches = mutableMapOf<String, ThePornDbMatch>()
        val bindings = mutableMapOf<String, LibraryNsfwBinding>()
        for (id in fileIds) {
            val path = file(owner, id)
            if (path.name !in rows && path.name + ".bak" !in rows) continue
            val json = record(path) ?: continue
            bindings[id] = nsfwBinding(json) ?: continue
            if (includeMetadata) ThePornDbMatch.from(json)?.let { matches[id] = it }
        }
        ThePornDbLibraryCache(matches, bindings)
    }

    fun bind(owner: String, fileId: String, match: ThePornDbMatch, epoch: Int): Boolean = synchronized(lock) {
        ThePornDbConfigStore.withCurrentRevision(epoch) {
            writeAtomic(file(owner, fileId), match.json())
            true
        } ?: false
    }

    fun clearCache(owner: String) = synchronized(lock) {
        try {
            val directory = folder(owner)
            val files = directory.list() ?: if (directory.exists()) error("Unable to read ThePornDB cache") else return@synchronized
            for (name in files.map { it.removeSuffix(".bak") }.filter { it.endsWith(".json") }.distinct()) {
                val path = File(directory, name)
                val previous = record(path) ?: continue
                val number = metaTubeNumber(previous.optString("number")) ?: continue
                writeAtomic(path, JSONObject().put("number", number))
            }
        } finally {
            ThePornDbArtwork.clear()
            ThePornDbConfigStore.invalidateMetadata()
        }
    }

    fun forget(owner: String) = synchronized(lock) { folder(owner).deleteRecursively() }

    private companion object { val lock = Any() }
}
