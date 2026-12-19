package com.snaix.pikpak.transfer

import android.content.ContentResolver
import android.os.SystemClock
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.snaix.pikpak.share.LocalMember
import com.snaix.pikpak.share.memberPath
import com.snaix.pikpak.share.resourceComponent
import com.snaix.pikpak.share.resourceTree
import java.io.File
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException

private const val ZIP_INPUT_LIMIT = 64L * 1024 * 1024
private const val ZIP_OUTPUT_LIMIT = 128L * 1024 * 1024
private const val ZIP_ENTRIES_LIMIT = 2_000

internal class ZipOutputError(val partialOutput: Boolean) : Exception()

internal class LocalZip private constructor(
    private val staged: File,
    val members: List<LocalMember>,
) : AutoCloseable {
    private data class Output(val document: DocumentFile, val directory: Boolean)

    fun selection(source: android.net.Uri, paths: Set<String>, name: String) =
        TransferPickerState.Zip(source, staged.name, staged.length(), paths, name)

    override fun close() { staged.delete() }

    fun extract(
        selected: Set<String>,
        destination: DocumentFile,
        directoryName: String,
        resolver: ContentResolver,
        checkpoint: () -> Unit,
        progress: (Int) -> Unit,
    ) {
        require(selected.isNotEmpty() && selected.all { key -> members.any { it.path == key } })
        require(resourceComponent(directoryName) && destination.isDirectory && destination.canWrite())
        val chosen = members.filter { it.path in selected }
        val total = chosen.fold(0L) { sum, file -> Math.addExact(sum, file.size) }
        require(total <= ZIP_OUTPUT_LIMIT)
        val deadline = SystemClock.elapsedRealtime() + 120_000L
        fun checkRead() {
            checkpoint()
            check(SystemClock.elapsedRealtime() < deadline) { "Extract timed out" }
        }
        checkRead()
        // Use a new document directory. Never write to or clean a pre-existing destination.
        check(destination.findFile(directoryName) == null) { "Extraction directory already exists" }
        val root = destination.createDirectory(directoryName) ?: error("Cannot create extraction directory")
        val created = mutableListOf(Output(root, directory = true))
        var written = 0L
        var previous = -1
        try {
            check(root.name == directoryName) { "Destination renamed the extraction directory" }
            ZipFile(staged).use { zip ->
                val directories = mutableMapOf("" to root)
                for (member in chosen) {
                    checkRead()
                    val entry = zip.getEntry(member.path) ?: error("Selected archive member disappeared")
                    check(!entry.isDirectory && entry.size == member.size)
                    val parts = memberPath(member.path)
                    var parent = root
                    var prefix = ""
                    for (part in parts.dropLast(1)) {
                        checkRead()
                        prefix = if (prefix.isEmpty()) part else "$prefix/$part"
                        parent = directories.getOrPut(prefix) {
                            check(parent.findFile(part) == null)
                            val child = parent.createDirectory(part) ?: error("Cannot create archive directory")
                            created += Output(child, directory = true)
                            check(child.name == part) { "Destination renamed an archive directory" }
                            child
                        }
                    }
                    val name = parts.last()
                    check(parent.findFile(name) == null)
                    val extension = name.substringAfterLast('.', "").lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                    val child = parent.createFile(mime, name)
                        ?: error("Cannot create archive member")
                    created += Output(child, directory = false)
                    if (child.name != name) {
                        check(parent.findFile(name) == null && child.renameTo(name)) { "Destination changed the archive name" }
                    }
                    check(child.name == name) { "Destination renamed an archive member" }
                    val crc = CRC32()
                    var memberBytes = 0L
                    zip.getInputStream(entry).use { source ->
                        val sink = resolver.openOutputStream(child.uri, "w") ?: error("Cannot open archive member")
                        sink.use {
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                checkRead()
                                val bytes = source.read(buffer, 0, minOf(buffer.size.toLong(), member.size - memberBytes + 1).toInt())
                                if (bytes < 0) break
                                memberBytes += bytes
                                check(memberBytes <= member.size)
                                crc.update(buffer, 0, bytes)
                                it.write(buffer, 0, bytes)
                                written += bytes
                                val percent = if (total == 0L) 0 else (100 * written / total).toInt().coerceAtMost(99)
                                if (percent != previous) {
                                    previous = percent
                                    progress(percent)
                                }
                            }
                        }
                    }
                    check(memberBytes == member.size && crc.value == entry.crc) { "Corrupt archive member" }
                }
                checkRead()
            }
            progress(100)
        } catch (error: Exception) {
            val removed = cleanCreated(created, resolver)
            if (error is CancellationException && removed) throw error
            throw ZipOutputError(partialOutput = !removed)
        }
    }

    private fun cleanCreated(created: List<Output>, resolver: ContentResolver): Boolean {
        var removedAll = true
        for ((document, directory) in created.asReversed()) {
            val removed = runCatching {
                val uri = document.uri
                val empty = !directory || if (uri.scheme == "file") File(checkNotNull(uri.path)).list()?.isEmpty() == true
                    else SafTreeDocuments(resolver).children(uri).isEmpty()
                empty && document.delete()
            }.getOrDefault(false)
            if (!removed) removedAll = false
        }
        return removedAll
    }

    companion object {
        private val archiveName = Regex("resource-archive-[-0-9]+[.]zip")

        fun discard(directory: File, name: String) {
            if (archiveName.matches(name)) File(directory, name).delete()
        }

        fun reopen(directory: File, draft: TransferPickerState.Zip, checkpoint: () -> Unit): LocalZip {
            require(archiveName.matches(draft.staged) && resourceComponent(draft.name))
            val file = File(directory, draft.staged)
            require(file.isFile && file.length() == draft.size && draft.size in 1..ZIP_INPUT_LIMIT)
            val members = inspect(file, checkpoint)
            require(draft.paths.isNotEmpty() && members.mapTo(hashSetOf(), LocalMember::path).containsAll(draft.paths))
            return LocalZip(file, members)
        }

        private fun inspect(staged: File, checkpoint: () -> Unit) = ZipFile(staged).use { archive ->
            require(archive.size() <= ZIP_ENTRIES_LIMIT)
            val seen = HashSet<String>()
            val files = mutableListOf<LocalMember>()
            val directories = mutableListOf<String>()
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                checkpoint()
                val entry = entries.nextElement()
                val path = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
                memberPath(path)
                require(seen.add(path)) { "Duplicate archive path" }
                if (entry.isDirectory) directories += path
                else {
                    require(entry.size in 0..ZIP_OUTPUT_LIMIT)
                    files += LocalMember(path, entry.size)
                }
            }
            val names = files.mapTo(hashSetOf(), LocalMember::path)
            for (directory in directories) {
                val parts = memberPath(directory)
                require((1..parts.size).none { parts.take(it).joinToString("/") in names })
            }
            resourceTree(files)
            files
        }

        fun read(input: InputStream, cache: File, checkpoint: () -> Unit): LocalZip {
            val staged = File.createTempFile("resource-archive-", ".zip", cache)
            try {
                val deadline = SystemClock.elapsedRealtime() + 30_000L
                staged.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        checkpoint()
                        check(SystemClock.elapsedRealtime() < deadline) { "Archive read timed out" }
                        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), ZIP_INPUT_LIMIT - total + 1).toInt())
                        if (read < 0) break
                        total += read
                        require(total <= ZIP_INPUT_LIMIT)
                        output.write(buffer, 0, read)
                    }
                }
                val members = inspect(staged, checkpoint)
                return LocalZip(staged, members)
            } catch (error: Exception) {
                staged.delete()
                throw error
            }
        }
    }
}
