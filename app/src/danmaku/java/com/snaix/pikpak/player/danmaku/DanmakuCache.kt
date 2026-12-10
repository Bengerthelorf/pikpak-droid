package com.snaix.pikpak.player.danmaku

import android.util.AtomicFile
import com.snaix.pikpak.drive.preview.digestKey
import java.io.File
import java.io.IOException
import org.json.JSONObject

/** Share successful responses across player instances, including fullscreen and PiP recreation. */
internal class DanmakuCache(cacheDir: File, private val owner: String?) {
    private val directory = File(cacheDir, "danmaku")

    fun <T> cached(service: String, path: String, query: String, parse: (JSONObject) -> T): T? =
        read(digestKey(owner.orEmpty(), service, path, query), parse)

    private fun <T> read(key: String, parse: (JSONObject) -> T): T? = synchronized(directoryLock) {
        val file = File(directory, "$key.json")
        if (file.fresh()) runCatching { parse(JSONObject(file.readText())) }.getOrNull() else null
    }

    fun <T> load(service: String, path: String, query: String, fetch: () -> JSONObject, parse: (JSONObject) -> T): T {
        val key = digestKey(owner.orEmpty(), service, path, query)
        val file = File(directory, "$key.json")
        // Coalesce duplicate requests without holding the directory lock during network I/O.
        return synchronized(requestLocks[key.hashCode().and(Int.MAX_VALUE) % requestLocks.size]) {
            read(key, parse)?.let { return@synchronized it }
            val response = fetch()
            val result = parse(response)
            synchronized(directoryLock) {
                try {
                    directory.mkdirs()
                    val output = AtomicFile(file)
                    val stream = output.startWrite()
                    try {
                        stream.write(response.toString().toByteArray())
                        output.finishWrite(stream)
                    } catch (error: IOException) {
                        output.failWrite(stream)
                        throw error
                    }
                    trim()
                } catch (_: IOException) {
                    // Playback can continue even when Android reclaims the cache.
                }
            }
            result
        }
    }

    private fun File.fresh() = isFile && System.currentTimeMillis() - lastModified() in 0 until TTL_MS

    private fun trim() {
        var bytes = 0L
        directory.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
            if (!file.fresh() || bytes + file.length() > MAX_BYTES) file.delete()
            else bytes += file.length()
        }
    }

    private companion object {
        const val TTL_MS = 6 * 60 * 60_000L
        const val MAX_BYTES = 32 * 1024 * 1024L
        val directoryLock = Any()
        val requestLocks = Array(16) { Any() }
    }
}
