package com.snaix.pikpak.transfer

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Gateway
import com.snaix.pikpak.cloud.files
import com.snaix.pikpak.cloud.safeFileName
import com.snaix.pikpak.drive.renameKey
import com.snaix.pikpak.settings.appString
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONArray

internal class DurableTreeExport(
    private val record: DurableDownload,
    directory: File,
    private val documents: TreeDocuments,
    private val gateway: Gateway,
    private val storage: DownloadStorage,
    private val copy: (InputStream, OutputStream, TransferControl, TransferProgress, (TransferProgress) -> Unit) -> Unit,
) {
    private val journal = TreeDownloadJournal(File(directory, "items"))
    private data class Work(val file: CloudFile, val item: String, val parent: Uri, val ancestors: Set<String>)

    fun run(control: TransferControl, report: (TransferProgress) -> Unit): Int {
        val root = document(DocumentsContract.getTreeDocumentId(record.destination))
        val pending = ArrayDeque<Work>()
        fun addChildren(children: List<CloudFile>, key: String, parent: Uri, ancestors: Set<String>) {
            for (index in children.indices.reversed()) pending.addFirst(Work(children[index], journal.item(key, index), parent, ancestors))
        }
        addChildren(record.files, "root", root, emptySet())
        var completed = 0
        while (pending.isNotEmpty()) {
            control.checkpoint()
            val work = pending.removeFirst()
            val file = work.file
            val saved = journal.read(work.item)
            if (saved?.phase == TreeDownloadJournal.Phase.Creating) throw TransferDestinationUnverified()
            val progress = TransferProgress(TransferStage.Preparing, file.name, completed, record.total)
            if (file.folder) {
                check(file.id !in work.ancestors) { appString(R.string.model_remote_folder_loop) }
                report(progress)
                val children = journal.children(work.item) {
                    control.inSession {
                        val listing = gateway.call("files", "parent" to file.id) as? JSONArray
                            ?: error(appString(R.string.model_open_folder_failed))
                        listing.files().distinctBy(CloudFile::id)
                    }
                }
                val destination = control.inSession {
                    saved?.let { verify(work, it).first } ?: checkNotNull(create(work, Document.MIME_TYPE_DIR).uri)
                }
                addChildren(children, work.item, destination, work.ancestors + file.id)
                continue
            }
            if (saved?.phase == TreeDownloadJournal.Phase.Completed) {
                val actual = control.inSession { verify(work, saved).second }
                if (actual.size != null && actual.size != saved.bytes) throw TransferDestinationUnverified()
                journal.clearStage(work.item)
                completed++
                continue
            }

            val staged = journal.stage(work.item)
            val partial = File(staged.parentFile, "data.part")
            val downloaded = maxOf(staged.length(), partial.length())
            val known = file.fileSize?.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
            // Writing needs a complete private source. A missing stage cannot safely authorize reusing a provider target.
            if (saved?.phase == TreeDownloadJournal.Phase.Writing && !staged.isFile) throw TransferDestinationUnverified()
            val fetching = progress.copy(stage = TransferStage.Downloading, bytes = downloaded, byteTotal = known)
            if (!staged.isFile) {
                if (storage.check(listOf(file), record.destination, tree = true, stageRoot = staged.parentFile!!,
                        staged = downloaded).insufficient) throw TransferSpaceExhausted()
                report(fetching)
                control.inSession {
                    check(staged.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                    gateway.transfer("download", control, fetching, "id" to file.id, "path" to staged.path)
                }
            }
            control.checkpoint()
            if (!staged.isFile || known != null && staged.length() != known) throw TransferDestinationUnverified()
            val bytes = staged.length()
            val saving = fetching.copy(stage = TransferStage.Saving, bytes = 0, byteTotal = bytes)
            report(saving)
            control.inSession {
                val existing = saved?.let { verify(work, it) }
                val receipt = saved ?: run {
                    checkWriteSpace(file, staged, bytes)
                    create(work, "application/octet-stream")
                }
                val target = checkNotNull(receipt.uri)
                val matched = if (saved != null) compareTransferOutput(staged, read(target), control) else OutputMatch.Prefix
                if (matched == OutputMatch.Different || existing?.second?.size?.let { it > bytes } == true) {
                    throw TransferDestinationUnverified()
                }
                if (matched != OutputMatch.Complete) {
                    checkWriteSpace(file, staged, bytes)
                    val checkpoint = receipt.copy(phase = TreeDownloadJournal.Phase.Writing, bytes = 0)
                    journal.write(work.item, checkpoint)
                    val output = documents.write(target)
                    var savedBytes = 0L
                    output.use { sink ->
                        staged.inputStream().use {
                            copy(it, sink, control, saving) { step ->
                                if (step.bytes - savedBytes >= 8 * 1024 * 1024) {
                                    journal.write(work.item, checkpoint.copy(bytes = step.bytes))
                                    savedBytes = step.bytes
                                }
                                report(step)
                            }
                        }
                    }
                    val size = verify(work, receipt).second.size
                    if (size != bytes && compareTransferOutput(staged, read(target), control) != OutputMatch.Complete) {
                        throw TransferDestinationUnverified()
                    }
                }
                journal.write(work.item, receipt.copy(phase = TreeDownloadJournal.Phase.Completed, bytes = bytes))
            }
            journal.clearStage(work.item)
            completed++
            report(saving.copy(completed = completed, bytes = bytes))
        }
        return completed
    }

    private fun checkWriteSpace(file: CloudFile, staged: File, bytes: Long) {
        val known = file.copy(fileSize = bytes.toULong())
        if (storage.check(listOf(known), record.destination, tree = true, stageRoot = staged.parentFile!!,
                staged = bytes).insufficient) throw TransferSpaceExhausted()
    }

    private fun read(uri: Uri): InputStream = documents.read(uri)

    private fun document(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(record.destination, id)

    private fun verify(work: Work, entry: TreeDownloadJournal.Entry): Pair<Uri, DocumentRow> {
        val uri = entry.uri ?: throw TransferDestinationUnverified()
        if (uri.authority != record.destination.authority ||
            DocumentsContract.getTreeDocumentId(uri) != DocumentsContract.getTreeDocumentId(record.destination) ||
            entry.fileId != work.file.id) throw TransferDestinationUnverified()
        val id = DocumentsContract.getDocumentId(uri)
        val row = documents.children(work.parent).singleOrNull { it.id == id } ?: throw TransferDestinationUnverified()
        if (row.name != entry.name || (row.mime == Document.MIME_TYPE_DIR) != work.file.folder) throw TransferDestinationUnverified()
        return uri to row
    }

    private fun create(work: Work, mime: String): TreeDownloadJournal.Entry {
        val before = documents.children(work.parent)
        val occupied = before.mapTo(hashSetOf()) { renameKey(it.name) }
        val original = safeFileName(work.file.name)
        val dot = original.lastIndexOf('.').takeIf { !work.file.folder && it > 0 } ?: original.length
        val name = if (renameKey(original) !in occupied) original else generateSequence(2) { it + 1 }.map {
            original.substring(0, dot) + " (" + it + ")" + original.substring(dot)
        }.first { renameKey(it) !in occupied }
        journal.write(work.item, TreeDownloadJournal.Entry(TreeDownloadJournal.Phase.Creating, fileId = work.file.id))
        val uri = documents.create(work.parent, mime, name) ?: throw TransferDestinationUnverified()
        val id = DocumentsContract.getDocumentId(uri)
        if (uri.authority != record.destination.authority || before.any { it.id == id } ||
            id == DocumentsContract.getDocumentId(work.parent)) throw TransferDestinationUnverified()
        val row = documents.children(work.parent).singleOrNull { it.id == id } ?: throw TransferDestinationUnverified()
        if ((row.mime == Document.MIME_TYPE_DIR) != work.file.folder) throw TransferDestinationUnverified()
        return TreeDownloadJournal.Entry(TreeDownloadJournal.Phase.Open, document(id), fileId = work.file.id, name = row.name)
            .also { journal.write(work.item, it) }
    }
}

internal data class DocumentRow(val id: String, val name: String, val mime: String, val size: Long?)

internal interface TreeDocuments {
    fun children(parent: Uri): List<DocumentRow>
    fun create(parent: Uri, mime: String, name: String): Uri?
    fun read(uri: Uri): InputStream
    fun write(uri: Uri): OutputStream
}

internal class SafTreeDocuments(private val resolver: ContentResolver) : TreeDocuments {
    override fun children(parent: Uri): List<DocumentRow> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        return resolver.query(uri, projection, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: throw TransferDestinationUnverified()
                    val name = cursor.getString(1) ?: throw TransferDestinationUnverified()
                    val mime = cursor.getString(2) ?: throw TransferDestinationUnverified()
                    add(DocumentRow(id, name, mime, if (cursor.isNull(3)) null else cursor.getLong(3).takeIf { it >= 0 }))
                }
            }
        } ?: throw TransferDestinationUnverified()
    }

    override fun create(parent: Uri, mime: String, name: String): Uri? =
        DocumentsContract.createDocument(resolver, parent, mime, name)

    override fun read(uri: Uri): InputStream = resolver.openInputStream(uri) ?: throw TransferDestinationUnverified()

    override fun write(uri: Uri): OutputStream =
        resolver.openOutputStream(uri, "wt") ?: error(appString(R.string.model_write_target_failed))
}

internal enum class OutputMatch { Different, Prefix, Complete }

/** An uncertain provider acknowledgement may be adopted when its bytes match the private stage. */
internal fun compareTransferOutput(source: File, destination: InputStream, control: TransferControl): OutputMatch {
    destination.use { target ->
        source.inputStream().use { original ->
            val actual = ByteArray(64 * 1024)
            val expected = ByteArray(actual.size)
            while (true) {
                control.checkpoint()
                val size = target.read(actual)
                if (size < 0) return if (original.read() < 0) OutputMatch.Complete else OutputMatch.Prefix
                var filled = 0
                while (filled < size) {
                    val count = original.read(expected, filled, size - filled)
                    if (count <= 0) return OutputMatch.Different
                    filled += count
                }
                for (i in 0 until size) if (actual[i] != expected[i]) return OutputMatch.Different
            }
        }
    }
}
