package com.snaix.pikpak.library.metatube

import android.util.AtomicFile
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.sync.SYNC_HEADER
import com.snaix.pikpak.cloud.Gateway
import com.snaix.pikpak.cloud.files
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

private const val TEXT_PREVIEW_LIMIT = 128 * 1024

internal fun sourceDigest(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return buildString(32) {
        for (index in 0 until 16) {
            val byte = digest[index].toInt() and 255
            append("0123456789abcdef"[byte ushr 4])
            append("0123456789abcdef"[byte and 15])
        }
    }
}

/** One authoritative directory listing per folder per pass. Core's plain upload returns the
 * local filename in its id field, so locate a newly created object through its parent.
 */
internal class SourceSyncDrive(private val api: Gateway, cache: File, private val maxBytes: Int = TEXT_PREVIEW_LIMIT,
    private val access: com.snaix.pikpak.sync.SyncAccess? = null) {
    constructor(access: com.snaix.pikpak.sync.SyncAccess, cache: File, maxBytes: Int = TEXT_PREVIEW_LIMIT) :
        this(access.api, cache, maxBytes, access)

    val root get() = checkNotNull(access).root
    fun fingerprint(value: String) = checkNotNull(access).fingerprint(value)
    fun document(file: CloudFile, body: String) = SourceCloudDocument(file, body, fingerprint(file.id + "\n" + body))

    private val bodies = File(cache, "bodies")
    private val staging = File(cache, "upload")
    private val usedBodies = mutableSetOf<String>()
    private val listings = mutableMapOf<String, List<CloudFile>>()

    fun files(parent: String): List<CloudFile> = listings.getOrPut(parent) {
        val result = api.call("files", "parent" to parent)
        require(result is JSONArray) { "Could not read source directory" }
        result.files()
    }

    fun refresh(parent: String) { listings.remove(parent) }
    fun refreshListings() = listings.clear()

    fun rename(parent: String, file: CloudFile, name: String): CloudFile {
        api.call("rename", "id" to file.id, "name" to name)
        refresh(parent)
        return checkNotNull(files(parent).find { it.id == file.id && it.name == name }) { "Waiting for cloud rename" }
    }

    fun move(parent: String, file: CloudFile, target: String) {
        api.call("move", "ids" to listOf(file.id), "parent" to target)
        refresh(parent)
        refresh(target)
        check(files(target).any { it.id == file.id }) { "Waiting for cloud move" }
    }

    fun trash(parent: String, file: CloudFile) {
        api.call("remove", "ids" to listOf(file.id))
        refresh(parent)
    }

    private fun exact(parent: String, name: String, directory: Boolean): CloudFile? {
        val rows = files(parent).filter { it.name == name }
        check(rows.all { it.folder == directory }) { "Unexpected object at $name" }
        // Concurrent first-time setup can create two folders. Every client chooses the oldest.
        return if (directory) rows.minWithOrNull(compareBy({ it.created }, { it.id }))
            else rows.maxWithOrNull(compareBy({ it.modified }, { it.created }, { it.id }))
    }

    fun existingFolder(parent: String, name: String): String? = exact(parent, name, true)?.id

    fun folder(parent: String, name: String): String {
        exact(parent, name, true)?.let { return it.id }
        api.call("mkdir", "parent" to parent, "name" to name)
        listings.remove(parent)
        return checkNotNull(exact(parent, name, true)) { "Waiting for cloud directory $name" }.id
    }

    fun file(parent: String, name: String): CloudFile? = exact(parent, name, false)

    fun create(parent: String, name: String, content: String): CloudFile {
        file(parent, name)?.let { return it }
        require(name.length <= 240 && '/' !in name && '\\' !in name)
        val plain = content.toByteArray(Charsets.UTF_8)
        require(plain.size in 1..maxBytes) { "Source document is too large" }
        check(access != null || name == SYNC_HEADER)
        val bytes = access?.seal(name, plain) ?: plain
        check(staging.isDirectory || staging.mkdirs())
        val staged = File(staging, name)
        try {
            staged.writeBytes(bytes)
            api.call("upload", "parent" to parent, "path" to staged.path)
        } finally {
            staged.delete()
        }
        listings.remove(parent)
        return checkNotNull(file(parent, name)) { "Waiting for cloud file $name" }
    }

    fun read(file: CloudFile, fresh: Boolean = false): String {
        check(access != null || file.name == SYNC_HEADER)
        val limit = if (access == null) maxBytes.toLong() else maxBytes * 2L + 256
        require(file.bytes in 1L..limit) { "Invalid size for ${file.name}" }
        fun unpack(data: ByteArray): String {
            val text = data.decodeToString(throwOnInvalidSequence = true)
            val body = access?.open(file.name, text) ?: text
            require(body.toByteArray().size <= maxBytes)
            return body
        }
        val key = sourceDigest("${file.id}\n${file.modified}\n${file.bytes}")
        usedBodies.add(key)
        val cached = AtomicFile(File(bodies, key))
        if (!fresh && file.modified.isNotEmpty() && cached.baseFile.isFile) {
            runCatching {
                val data = cached.readFully()
                require(data.size.toLong() == file.bytes)
                unpack(data)
            }.getOrNull()?.let { return it }
        }
        val bytes = if (file.bytes <= TEXT_PREVIEW_LIMIT) {
            val response = api.call("text", "id" to file.id) as JSONObject
            require(!response.getBoolean("truncated")) { "Incomplete file ${file.name}" }
            response.getString("text").toByteArray(Charsets.UTF_8)
        } else {
            check(staging.isDirectory || staging.mkdirs())
            val pending = File(staging, "download-" + key)
            check(pending.isDirectory || pending.mkdirs())
            val download = File(pending, "body")
            try {
                api.call("download", "id" to file.id, "path" to download.path)
                check(download.length() == file.bytes) { "Incomplete file ${file.name}" }
                download.readBytes()
            } finally {
                pending.deleteRecursively()
            }
        }
        check(bytes.size.toLong() == file.bytes) { "Incomplete source file ${file.name}" }
        val body = unpack(bytes)
        if (file.modified.isNotEmpty()) {
            check(bodies.isDirectory || bodies.mkdirs())
            val stream = cached.startWrite()
            try {
                stream.write(bytes)
                cached.finishWrite(stream)
            } catch (error: Exception) {
                cached.failWrite(stream)
                throw error
            }
        }
        return body
    }

    fun pruneCache() {
        bodies.listFiles()?.filter { it.name !in usedBodies }?.forEach(File::delete)
    }
}
