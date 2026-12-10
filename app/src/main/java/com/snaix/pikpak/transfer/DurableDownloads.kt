package com.snaix.pikpak.transfer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.player.OfflineDownload
import com.snaix.pikpak.player.mediaCategory
import com.snaix.pikpak.player.withinDownloadTree
import com.snaix.pikpak.settings.appString
import java.io.File
import java.util.UUID
import org.json.JSONObject

internal data class DurableDownload(
    val id: String,
    val owner: String,
    val files: List<CloudFile>,
    val destination: Uri,
    val startedAt: Long,
    val tree: Boolean,
) {
    val file: CloudFile get() = files.first()
    val total: Int? get() = files.size.takeIf { files.none(CloudFile::folder) }
    val title: String get() = files.singleOrNull()?.name ?: appString(R.string.model_item_count, files.size)
}

private const val WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION

internal interface DownloadWriteGrants {
    fun isDocument(uri: Uri): Boolean
    fun hasWrite(uri: Uri): Boolean
    fun takeWrite(uri: Uri)
    fun releaseWrite(uri: Uri)
    fun isTree(uri: Uri): Boolean = false
    fun persisted(uri: Uri): Int = if (hasWrite(uri)) WRITE else 0
    fun take(uri: Uri, flags: Int) = takeWrite(uri)
    fun release(uri: Uri, flags: Int) = releaseWrite(uri)
}

/** Account-scoped download journal and grant ownership. SAF result receipts expire with task history. */
internal class DurableDownloads(private val root: File, private val grants: DownloadWriteGrants) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "resumable-downloads"), object : DownloadWriteGrants {
        private val resolver = context.contentResolver
        override fun isDocument(uri: Uri) = DocumentsContract.isDocumentUri(context, uri) && !DocumentsContract.isTreeUri(uri)
        override fun isTree(uri: Uri) = DocumentsContract.isTreeUri(uri)
        override fun hasWrite(uri: Uri) = (persisted(uri) and WRITE) != 0
        override fun takeWrite(uri: Uri) = take(uri, WRITE)
        override fun releaseWrite(uri: Uri) = release(uri, WRITE)
        override fun persisted(uri: Uri): Int = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }?.let {
            (if (it.isReadPermission) READ else 0) or (if (it.isWritePermission) WRITE else 0)
        } ?: 0
        override fun take(uri: Uri, flags: Int) = resolver.takePersistableUriPermission(uri, flags)
        override fun release(uri: Uri, flags: Int) = resolver.releasePersistableUriPermission(uri, flags)
    })

    private enum class Phase { Downloading, Writing, Completed, Cancelled }
    private data class Journal(
        val transfer: DurableDownload, val phase: Phase, val owned: Int, val bytes: Long = 0,
        val resumeWrite: Boolean = false, val replaced: Boolean = false,
    )
    data class Recovered(
        val transfer: DurableDownload, val status: TransferStatus, val bytes: Long,
        val completed: Int = 0, val reason: TransferPauseReason? = null, val writing: Boolean = false,
    )

    fun create(owner: String, file: CloudFile, uri: Uri): DurableDownload? = create(owner, listOf(file), uri, tree = false)

    fun create(owner: String, files: List<CloudFile>, uri: Uri, tree: Boolean): DurableDownload? = synchronized(lock) {
        val source = files.map { CloudFile(it.id, it.name, it.folder, bytes = it.bytes.coerceAtLeast(0), fileSize = it.fileSize) }
        val record = DurableDownload(UUID.randomUUID().toString(), owner, source, uri, System.currentTimeMillis(), tree)
        if (!valid(record)) return null
        val present = runCatching { grants.persisted(uri) }.getOrNull() ?: return null
        val peers = journals().filter { it.transfer.destination == uri && it.phase in activePhases }
        // A single document must have one writer. Trees can hold multiple independent exports.
        if (!tree && peers.isNotEmpty()) return null
        val missing = required(record) and present.inv()
        val managed = peers.fold(missing) { flags, peer -> flags or peer.owned }
        val journal = Journal(record, Phase.Downloading, managed)
        try {
            write(journal)
            if (missing != 0) grants.take(uri, missing)
            check(hasGrant(record))
            if (!tree && mediaCategory(record.file.id, record.file.name) != null && present and READ == 0) {
                val withRead = journal.copy(owned = journal.owned or READ)
                write(withRead)
                val persistedRead = runCatching {
                    grants.take(uri, READ)
                    grants.persisted(uri) and READ != 0
                }.getOrDefault(false)
                if (!persistedRead) {
                    write(journal)
                }
            }
            claimed.add(directory(record).path)
            record
        } catch (_: Exception) {
            remove(read(directory(record)) ?: journal)
            null
        }
    }

    /** Only migrate an alias supplied by the authenticated account layer. */
    fun recover(owner: String, verifiedLegacyOwner: String? = null): List<Recovered> = synchronized(lock) {
        journals().filter { it.transfer.owner == owner || it.transfer.owner == verifiedLegacyOwner }.mapNotNull { original ->
            if (directory(original.transfer).path in claimed) return@mapNotNull null
            val journal = if (original.transfer.owner == owner) original else {
                original.copy(transfer = original.transfer.copy(owner = owner)).also(::write)
            }
            val record = journal.transfer
            val directory = directory(record)
            val tree = TreeDownloadJournal(File(directory, "items")).takeIf { record.tree }
            val entries = runCatching { tree?.entries().orEmpty() }.getOrNull()
            val reason = when {
                journal.phase !in activePhases -> null
                entries == null || entries.any { it.phase == TreeDownloadJournal.Phase.Creating } ->
                    TransferPauseReason.DestinationUnverified
                !hasGrant(record) -> TransferPauseReason.AccessLost
                else -> TransferPauseReason.Recovered
            }
            val status = when (journal.phase) {
                Phase.Completed -> TransferStatus.Completed
                Phase.Cancelled -> TransferStatus.Cancelled
                Phase.Writing -> if (journal.resumeWrite && hasGrant(record)) TransferStatus.Paused else TransferStatus.Interrupted
                Phase.Downloading -> if (record.tree || reason != TransferPauseReason.AccessLost) TransferStatus.Paused else TransferStatus.Interrupted
            }
            val writing = entries.orEmpty().firstOrNull { it.phase == TreeDownloadJournal.Phase.Writing }
            val bytes = if (status == TransferStatus.Completed) journal.bytes else writing?.bytes ?:
                tree?.partialBytes() ?: maxOf(File(directory, "data").length(), File(directory, "data.part").length())
            val complete = if (tree != null) entries.orEmpty().count { it.phase == TreeDownloadJournal.Phase.Completed && it.fileId != null }
                else if (status == TransferStatus.Completed) 1 else 0
            if (status == TransferStatus.Paused) claimed.add(directory.path)
            if (status == TransferStatus.Interrupted || status == TransferStatus.Cancelled) remove(journal)
            if (status == TransferStatus.Completed) cleanupCompleted(journal)
            Recovered(record, status, bytes, complete, reason.takeIf { status == TransferStatus.Paused },
                writing != null || journal.phase == Phase.Writing)
        }.sortedByDescending { it.transfer.startedAt }
    }

    fun staging(record: DurableDownload): File = synchronized(lock) {
        val current = requireClaim(record)
        if (current.phase == Phase.Cancelled) throw TransferStopped()
        check(current.phase in activePhases)
        if (!hasGrant(record)) throw TransferAccessLost()
        directory(record)
    }

    fun beginWriting(record: DurableDownload) = synchronized(lock) {
        val current = requireClaim(record)
        if (current.phase == Phase.Cancelled) throw TransferStopped()
        check(current.phase in activePhases)
        if (!hasGrant(record)) throw TransferAccessLost()
        if (!record.tree) {
            journals().filter { it.phase == Phase.Completed && !it.replaced && it.transfer.destination == record.destination }
                .forEach { previous ->
                    val invalidated = previous.copy(replaced = true)
                    write(invalidated)
                    cleanupCompleted(invalidated)
                }
        }
        write(requireClaim(record).copy(phase = Phase.Writing))
    }

    fun finished(record: DurableDownload, bytes: Long = 0) = synchronized(lock) {
        val current = requireClaim(record)
        if (current.phase == Phase.Cancelled) throw TransferStopped()
        write(current.copy(phase = Phase.Completed, bytes = bytes))
    }

    fun cancel(record: DurableDownload) = synchronized(lock) {
        val current = requireClaim(record)
        if (current.phase != Phase.Completed) write(current.copy(phase = Phase.Cancelled))
    }

    fun restoreAccess(record: DurableDownload, uri: Uri): Boolean = synchronized(lock) {
        if (!record.tree || uri != record.destination) return false
        val journal = requireClaim(record)
        if (journal.phase !in activePhases) return false
        val missing = required(record) and grants.persisted(uri).inv()
        if (missing != 0) {
            write(journal.copy(owned = journal.owned or missing))
            grants.take(uri, missing)
        }
        hasGrant(record)
    }

    fun outputs(owner: String, id: String): List<TransferOutput> = synchronized(lock) {
        if (!validId(id)) return emptyList()
        val journal = read(File(root, id))?.takeIf { it.transfer.owner == owner } ?: return emptyList()
        val record = journal.transfer
        if (record.tree) TreeDownloadJournal(File(directory(record), "items")).completed()
        else if (journal.phase == Phase.Completed) listOf(TransferOutput(record.file.id, record.destination, journal.bytes))
        else emptyList()
    }

    fun offlineCandidates(owner: String): List<OfflineDownload> = synchronized(lock) {
        journals().filter { it.transfer.owner == owner && it.phase == Phase.Completed && !it.replaced }
            .sortedByDescending { it.transfer.startedAt }
            .flatMap { journal ->
                val record = journal.transfer
                val readable = runCatching { grants.persisted(record.destination) and READ != 0 }.getOrDefault(false)
                playableOutputs(journal).map { it.copy(hasGrant = readable) }
            }
    }

    private fun playableOutputs(journal: Journal): List<OfflineDownload> {
        if (journal.phase != Phase.Completed || journal.replaced) return emptyList()
        val record = journal.transfer
        fun media(id: String, name: String, uri: Uri, bytes: Long): OfflineDownload? {
            val category = mediaCategory(id, name) ?: return null
            if (bytes <= 0 || !id.matches(FILE_ID)) return null
            return OfflineDownload(id, name, uri, bytes, category == FileCategory.Audio, hasGrant = false)
        }
        if (!record.tree) return listOfNotNull(media(record.file.id, record.file.name, record.destination, journal.bytes))
        return TreeDownloadJournal(File(directory(record), "items")).entries().mapNotNull { entry ->
            val uri = entry.uri ?: return@mapNotNull null
            val id = entry.fileId ?: return@mapNotNull null
            val name = entry.name ?: return@mapNotNull null
            if (entry.phase != TreeDownloadJournal.Phase.Completed || !withinDownloadTree(record.destination, uri)) return@mapNotNull null
            media(id, name, uri, entry.bytes)
        }
    }

    fun release(record: DurableDownload, keep: Boolean): Unit = synchronized(lock) {
        if (!claimed.remove(directory(record).path)) return
        val journal = read(directory(record)) ?: return
        if (journal.phase == Phase.Completed) {
            cleanupCompleted(journal)
            journals().filter { it.phase == Phase.Completed && it.transfer.owner == record.owner }
                .sortedByDescending { it.transfer.startedAt }.drop(TransferHistory.LIMIT).forEach(::remove)
        } else if (!keep || journal.phase == Phase.Cancelled) remove(journal)
    }

    fun discardOwner(owner: String) = synchronized(lock) {
        journals().filter { it.transfer.owner == owner }.forEach { journal ->
            if (directory(journal.transfer).path !in claimed) remove(journal)
            else if (journal.phase != Phase.Completed) write(journal.copy(phase = Phase.Cancelled))
        }
    }

    private fun requireClaim(record: DurableDownload): Journal {
        val directory = directory(record)
        check(directory.path in claimed) { appString(R.string.model_download_unavailable) }
        val current = read(directory)
        check(current != null && current.transfer == record) { appString(R.string.model_download_record_expired) }
        return current
    }

    private fun directory(record: DurableDownload): File = File(root, record.id).also {
        check(validId(record.id) && it.canonicalFile.parentFile == root.canonicalFile)
    }

    private fun journals() = root.listFiles().orEmpty().mapNotNull(::read)

    private fun required(record: DurableDownload) = WRITE or if (record.tree) READ else 0

    private fun hasGrant(record: DurableDownload): Boolean = runCatching {
        (grants.persisted(record.destination) and required(record)) == required(record)
    }.getOrDefault(false)

    private fun cleanupCompleted(journal: Journal) {
        val record = journal.transfer
        if (record.tree) TreeDownloadJournal(File(directory(record), "items")).clearStages()
        File(directory(record), "data").delete()
        File(directory(record), "data.part").delete()
        val retained = if (journal.owned and READ != 0 && playableOutputs(journal).isNotEmpty()) READ else 0
        val releasable = journal.owned and retained.inv()
        if (releasable != 0 && releaseGrant(journal, releasable)) write(journal.copy(owned = retained))
    }

    private fun remove(journal: Journal) {
        releaseGrant(journal)
        directory(journal.transfer).deleteRecursively()
    }

    private fun releaseGrant(journal: Journal, owned: Int = journal.owned): Boolean {
        if (owned == 0) return true
        val record = journal.transfer
        return runCatching {
            val peers = journals().filter {
                it.transfer.id != record.id && it.transfer.destination == record.destination
            }
            val needed = peers.fold(0) { flags, peer ->
                val required = when {
                    peer.phase in activePhases -> required(peer.transfer) or
                        if (!peer.transfer.tree && mediaCategory(peer.transfer.file.id, peer.transfer.file.name) != null) READ else 0
                    owned and READ != 0 && playableOutputs(peer).isNotEmpty() -> READ
                    else -> 0
                }
                val inherited = owned and required
                if (inherited and peer.owned != inherited) write(peer.copy(owned = peer.owned or inherited))
                flags or required
            }
            val releasable = owned and needed.inv() and grants.persisted(record.destination)
            if (releasable != 0) grants.release(record.destination, releasable)
        }.isSuccess
    }

    private fun write(journal: Journal) {
        val record = journal.transfer
        val json = JSONObject().put("id", record.id).put("owner", record.owner)
            .put("files", encodeTransferFiles(record.files)).put("tree", record.tree).put("owned", journal.owned)
            .put("uri", record.destination.toString()).put("started", record.startedAt).put("phase", journal.phase.name)
            .put("writtenBytes", journal.bytes).put("resumeWrite", journal.resumeWrite).put("replaced", journal.replaced)
        writeAtomic(File(directory(record), "transfer.json"), json)
    }

    private fun read(directory: File): Journal? = runCatching {
        check(validId(directory.name) && directory.canonicalFile.parentFile == root.canonicalFile)
        val json = readAtomic(File(directory, "transfer.json")) ?: return null
        val files = json.optJSONArray("files")?.let(::decodeTransferFiles) ?: listOf(
            CloudFile(json.getString("file"), json.getString("title"), false, bytes = json.getLong("bytes")))
        val record = DurableDownload(json.getString("id"), json.getString("owner"), files,
            Uri.parse(json.getString("uri")), json.getLong("started"), json.optBoolean("tree"))
        check(record.id == directory.name && valid(record))
        Journal(record, Phase.valueOf(json.getString("phase")), json.optInt("owned", WRITE),
            json.optLong("writtenBytes"), json.optBoolean("resumeWrite"), json.optBoolean("replaced"))
    }.getOrNull()

    private fun valid(record: DurableDownload): Boolean {
        val uri = record.destination
        return validId(record.id) && record.owner.isNotBlank() && record.owner.length <= 128 &&
            record.files.isNotEmpty() && (record.tree || (record.files.size == 1 && !record.file.folder)) &&
            record.files.all { it.id.matches(FILE_ID) && it.name.length in 1..4096 && it.bytes >= 0 } &&
            uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank() &&
            uri.fragment == null && uri.encodedQuery == null && uri.toString().length <= 8192 &&
            runCatching { if (record.tree) grants.isTree(uri) else grants.isDocument(uri) }.getOrDefault(false)
    }

    private companion object {
        val FILE_ID = Regex("[A-Za-z0-9_-]{1,512}")
        val lock = Any()
        val claimed = mutableSetOf<String>()
        val activePhases = setOf(Phase.Downloading, Phase.Writing)
        fun validId(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
}
