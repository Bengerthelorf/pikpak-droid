package com.snaix.pikpak.share

import com.snaix.pikpak.drive.preview.ResourceNode
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val MAX_TORRENT = 2 * 1024 * 1024
private const val MAX_MEMBERS = 2_000

internal data class LocalMember(val path: String, val size: Long)
internal class UnsupportedTorrent : IllegalArgumentException()

internal suspend fun resourceCheckpoint(): () -> Unit {
    val caller = currentCoroutineContext()
    return { caller.ensureActive() }
}

internal fun resourceComponent(name: String) =
    name.isNotBlank() && name != "." && name != ".." && name.length <= 255 &&
        name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

internal fun memberPath(path: String): List<String> = path.split('/').also { parts ->
    require(path.length <= 4096 && parts.size <= 24 && parts.all(::resourceComponent))
}

internal fun resourceTree(members: List<LocalMember>): List<ResourceNode> {
    val root = TreeBranch()
    for ((path, size) in members) {
        val components = memberPath(path)
        val folder = components.dropLast(1).fold(root) { branch, name ->
            require(name !in branch.files) { "Conflicting resource paths" }
            branch.folders.getOrPut(name) { TreeBranch() }
        }
        val name = components.last()
        require(name !in folder.files && name !in folder.folders) { "Duplicate resource path" }
        folder.files[name] = ResourceNode(name, folder = false, size = size, path = path)
    }
    return root.entries()
}

private class TreeBranch {
    val files = linkedMapOf<String, ResourceNode>()
    val folders = linkedMapOf<String, TreeBranch>()
    fun entries(): List<ResourceNode> =
        folders.map { (name, nested) -> ResourceNode(name, folder = true, children = nested.entries()) } + files.values
}

internal fun readTorrent(input: InputStream, checkpoint: () -> Unit): List<LocalMember> {
    val sink = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        checkpoint()
        val read = input.read(buffer, 0, minOf(buffer.size, MAX_TORRENT + 1 - sink.size()))
        if (read < 0) break
        require(sink.size() + read <= MAX_TORRENT) { "Oversized torrent" }
        sink.write(buffer, 0, read)
    }
    val torrent = Bencode(sink.toByteArray(), checkpoint).read().dictionary()
    val info = torrent.getValue("info").dictionary()
    if ("meta version" in info) throw UnsupportedTorrent()
    val root = (info["name.utf-8"] ?: info.getValue("name")).text()
    require(resourceComponent(root))
    val pieceLength = info.getValue("piece length").number().also { require(it > 0) }
    val pieces = info.getValue("pieces") as? ByteArray ?: error("Invalid pieces")
    val files = info["files"]
    val single = info["length"]
    require((files == null) != (single == null))
    val entries = if (single != null) listOf(LocalMember(root, single.number())) else {
        checkNotNull(files).list().also { require(it.size in 1..MAX_MEMBERS) }.map { item ->
            val file = checkNotNull(item).dictionary()
            val path = (file["path.utf-8"] ?: file.getValue("path")).list().map { checkNotNull(it).text() }
            require(path.isNotEmpty() && path.all(::resourceComponent))
            LocalMember((listOf(root) + path).joinToString("/"), file.getValue("length").number())
        }
    }
    val total = entries.fold(0L) { sum, entry -> Math.addExact(sum, entry.size.also { require(it >= 0) }) }
    val expected = total / pieceLength + if (total % pieceLength != 0L) 1 else 0
    require(pieces.size % 20 == 0 && pieces.size / 20L == expected)
    resourceTree(entries)
    return entries
}

private fun Any.number(): Long = this as? Long ?: error("Invalid torrent integer")
private fun Any.list(): List<*> = this as? List<*> ?: error("Invalid torrent list")
private fun Any.text(): String = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(this as? ByteArray ?: error("Invalid torrent text"))).toString()

@Suppress("UNCHECKED_CAST")
private fun Any.dictionary(): Map<String, Any> = this as? Map<String, Any> ?: error("Invalid torrent dictionary")

private class Bencode(private val bytes: ByteArray, private val checkpoint: () -> Unit) {
    private var cursor = 0
    private var tokens = 0

    fun read(): Any = value(0).also { require(cursor == bytes.size) }

    private fun value(depth: Int): Any {
        require(depth < 32 && ++tokens <= 50_000)
        if (tokens % 128 == 1) checkpoint()
        return when (peek()) {
            'i' -> {
                cursor++
                number('e')
            }
            'l' -> {
                cursor++
                buildList { while (peek() != 'e') add(value(depth + 1)) }.also { cursor++ }
            }
            'd' -> {
                cursor++
                buildMap {
                    while (peek() != 'e') {
                        val key = byteString().toString(Charsets.ISO_8859_1)
                        require(key !in this)
                        put(key, value(depth + 1))
                    }
                }.also { cursor++ }
            }
            in '0'..'9' -> byteString()
            else -> error("Invalid torrent bencoding")
        }
    }

    private fun number(end: Char): Long {
        val start = cursor
        while (peek() != end) {
            require(cursor - start < 20)
            cursor++
        }
        val encoded = bytes.copyOfRange(start, cursor++).toString(Charsets.US_ASCII)
        val number = encoded.toLong()
        require(number.toString() == encoded)
        return number
    }

    private fun byteString(): ByteArray {
        val length = number(':')
        require(length in 0L..(bytes.size - cursor).toLong())
        val start = cursor
        cursor += length.toInt()
        return bytes.copyOfRange(start, cursor)
    }

    private fun peek(): Char {
        check(cursor in bytes.indices) { "Truncated torrent" }
        return bytes[cursor].toInt().and(0xff).toChar()
    }
}
