package com.snaix.pikpak

import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import java.io.File
import java.io.IOException

/** Account-private originals. Only clearing library data or removing the account evicts them. */
internal class LibraryArtworkStore(context: Context, owner: String) {
    private val directory = File(context.noBackupFilesDir, "library-artwork/${digestKey(owner)}")

    // Call on IO. Network and decoding never hold the storage lock.
    fun load(key: String, decode: (ByteArray) -> Bitmap?, fetch: () -> ByteArray?): Bitmap? {
        val file = AtomicFile(File(directory, digestKey(key)))
        val (epoch, saved) = synchronized(lock) {
            generations[directory] to try {
                if (file.baseFile.length() in 1L..MAX_BYTES) file.readFully() else null
            } catch (_: IOException) { null }
        }
        if (saved != null) decode(saved)?.let { return it }
        val bytes = fetch() ?: return null
        val bitmap = decode(bytes) ?: return null
        synchronized(lock) {
            if (generations[directory] != epoch) return null
            if (bytes.size <= MAX_BYTES) {
                try {
                    val output = file.startWrite()
                    try {
                        output.write(bytes)
                        file.finishWrite(output)
                    } catch (error: IOException) {
                        file.failWrite(output)
                    }
                } catch (_: IOException) {
                    // A full disk should not prevent displaying an already decoded poster.
                }
            }
        }
        return bitmap
    }

    fun clear() = synchronized(lock) {
        generations[directory] = (generations[directory] ?: 0L) + 1
        if (directory.exists() && !directory.deleteRecursively()) throw IOException("Cannot clear library artwork")
    }

    private companion object {
        const val MAX_BYTES = 3L * 1024 * 1024
        val lock = Any()
        val generations = mutableMapOf<File, Long>()
    }
}
