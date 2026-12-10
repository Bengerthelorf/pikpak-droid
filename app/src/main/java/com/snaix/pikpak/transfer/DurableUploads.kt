package com.snaix.pikpak.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.AtomicFile
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.settings.appString
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class UploadReceipt { Ready, Dispatching, Accepted, Uncertain }

internal data class UploadIdentity(val bytes: Long, val sha256: String) {
    companion object {
        fun read(input: InputStream, checkpoint: () -> Unit): UploadIdentity {
            val sha = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
                bytes = Math.addExact(bytes, count.toLong())
            }
            return UploadIdentity(bytes, sha.digest().joinToString("") { "%02x".format(it) })
        }
    }
}

internal data class UploadEntry(
    val source: Uri, val name: String, val parent: Int?, val identity: UploadIdentity?,
    val receipt: UploadReceipt = UploadReceipt.Ready, val folderId: String? = null,
)

internal data class DurableUpload(
    val owner: String, val destination: Folder, val title: String, val sources: List<Uri>, val entries: List<UploadEntry>,
    val ownedGrants: Set<Uri> = emptySet(), val id: String = UUID.randomUUID().toString(),
    val startedAt: Long = System.currentTimeMillis(), val backup: Boolean = false,
) {
    val fileCount get() = entries.count { it.identity != null }
    val completed get() = entries.count { it.identity != null && it.receipt == UploadReceipt.Accepted }
    val waitingReview get() = entries.any { it.receipt in setOf(UploadReceipt.Dispatching, UploadReceipt.Uncertain) }
    val done get() = entries.all { it.receipt == UploadReceipt.Accepted }
}

internal class UploadSourceChanged : Exception(appString(R.string.upload_source_changed))
internal class UploadSourceUnavailable : Exception(appString(R.string.upload_source_unavailable))
internal class UploadReceiptUncertain : Exception(appString(R.string.upload_waiting_receipt))

internal sealed interface BackupReservation {
    data class Ready(val plan: DurableUpload) : BackupReservation
    data object Same : BackupReservation
    data object Review : BackupReservation
    data object Full : BackupReservation
}

internal class DurableUploads(context: Context) {
    private val root = File(context.noBackupFilesDir, "upload-plans-v1")
    private val resolver = context.contentResolver
    private val flag = Intent.FLAG_GRANT_READ_URI_PERMISSION

    private fun held(uri: Uri) = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

    fun available(plan: DurableUpload) = plan.sources.all { uri -> runCatching { held(uri) }.getOrDefault(false) }

    fun create(plan: DurableUpload, persistSources: Boolean = true): DurableUpload = synchronized(lock) {
        val owned = mutableSetOf<Uri>()
        try {
            for (uri in plan.sources.takeIf { persistSources }.orEmpty()) {
                if (!held(uri) && runCatching { resolver.takePersistableUriPermission(uri, flag) }.isSuccess && held(uri)) {
                    owned += uri
                }
            }
            plan.copy(ownedGrants = owned).also(::save)
        } catch (error: Exception) {
            owned.forEach { runCatching { resolver.releasePersistableUriPermission(it, flag) } }
            throw error
        }
    }

    fun list(owner: String): List<DurableUpload> = synchronized(lock) {
        plans(File(root, digestKey(owner))).filter { it.owner == owner }
    }

    fun reserveBackup(owner: String, tree: Uri, destination: Folder, entry: UploadEntry): BackupReservation = synchronized(lock) {
        val catalog = list(owner).filter(DurableUpload::backup)
        fun key(uri: Uri) = uri.authority to android.provider.DocumentsContract.getDocumentId(uri)
        val prior = catalog.filter { plan ->
            plan.destination.id == destination.id && plan.entries.singleOrNull()?.let {
                key(it.source) == key(entry.source) || it.name.equals(entry.name, ignoreCase = true)
            } == true
        }
        if (prior.any(DurableUpload::waitingReview)) return BackupReservation.Review
        val matches = prior.filter {
            it.entries.single().let { old -> key(old.source) == key(entry.source) && old.name == entry.name && old.identity == entry.identity }
        }
        if (matches.any(DurableUpload::done)) return BackupReservation.Same
        matches.firstOrNull { it.sources == listOf(tree) && it.entries.single().source == entry.source }
            ?.let { return BackupReservation.Ready(it) }
        if (catalog.size >= 2_000) return BackupReservation.Full
        BackupReservation.Ready(create(DurableUpload(owner, destination, entry.name, listOf(tree), listOf(entry),
            backup = true), persistSources = false))
    }

    fun discard(owner: String) = synchronized(lock) { list(owner).forEach(::remove) }

    fun remove(plan: DurableUpload) = synchronized(lock) {
        val current = read(file(plan.owner, plan.id)) ?: return@synchronized
        check(current.owner == plan.owner && current.id == plan.id)
        val others = root.listFiles().orEmpty().flatMap(::plans).filterNot { it.id == plan.id }
        for (uri in current.ownedGrants) {
            val next = others.firstOrNull { uri in it.sources }
            if (next != null) {
                // Reload here in case another grant was already moved to this plan.
                val target = checkNotNull(read(file(next.owner, next.id)))
                save(target.copy(ownedGrants = target.ownedGrants + uri))
            } else if (held(uri)) {
                runCatching { resolver.releasePersistableUriPermission(uri, flag) }
            }
        }
        file(current.owner, current.id).delete()
    }

    fun dispatch(plan: DurableUpload, index: Int, send: () -> String?): DurableUpload {
        val entry = plan.entries[index]
        if (plan.waitingReview || entry.receipt != UploadReceipt.Ready) throw UploadReceiptUncertain()
        val dispatching = change(plan, index, entry.copy(receipt = UploadReceipt.Dispatching))
        val folderId = try {
            send().also { if (entry.identity == null) check(!it.isNullOrBlank()) }
        } catch (error: Exception) {
            change(dispatching, index, entry.copy(receipt = UploadReceipt.Uncertain))
            if (error is kotlinx.coroutines.CancellationException || error is TransferOwnerChanged ||
                (error is CloudError && error.code == "auth")) throw error
            throw UploadReceiptUncertain()
        }
        return change(dispatching, index, entry.copy(receipt = UploadReceipt.Accepted, folderId = folderId))
    }

    private fun change(plan: DurableUpload, index: Int, entry: UploadEntry): DurableUpload = synchronized(lock) {
        val current = checkNotNull(read(file(plan.owner, plan.id)))
        check(current.owner == plan.owner && current.id == plan.id && current.entries == plan.entries)
        current.copy(entries = current.entries.toMutableList().apply { this[index] = entry }).also(::save)
    }

    private fun plans(directory: File) = directory.list().orEmpty().mapNotNull {
        it.substringBefore(".json").takeIf { stem -> runCatching { UUID.fromString(stem) }.isSuccess }
    }.distinct().mapNotNull { stem -> read(AtomicFile(File(directory, "$stem.json"))) }

    private fun file(owner: String, id: String) = AtomicFile(File(File(root, digestKey(owner)), UUID.fromString(id).toString() + ".json"))

    private fun save(plan: DurableUpload) {
        val row = JSONObject().put("id", plan.id).put("owner", plan.owner).put("started", plan.startedAt).put("backup", plan.backup)
            .put("target", plan.destination.id).put("target_name", plan.destination.name).put("title", plan.title)
            .put("sources", JSONArray(plan.sources.map(Uri::toString))).put("owned", JSONArray(plan.ownedGrants.map(Uri::toString)))
            .put("items", JSONArray(plan.entries.map { entry ->
                JSONObject().put("source", entry.source.toString()).put("name", entry.name).put("parent", entry.parent)
                    .put("bytes", entry.identity?.bytes).put("sha", entry.identity?.sha256)
                    .put("receipt", entry.receipt.name).put("folder", entry.folderId)
            }))
        val target = file(plan.owner, plan.id)
        val output = target.startWrite()
        try {
            output.write(row.toString().encodeToByteArray())
            output.fd.sync()
            target.finishWrite(output)
        } catch (error: Exception) {
            target.failWrite(output)
            throw error
        }
    }

    private fun read(source: AtomicFile): DurableUpload? {
        val data = try {
            JSONObject(source.readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            return null
        }
        fun uris(key: String) = data.getJSONArray(key).let { list -> List(list.length()) { Uri.parse(list.getString(it)) } }
        val entries = data.getJSONArray("items").objects().mapIndexed { index, item ->
            val parent = if (item.isNull("parent")) null else item.getInt("parent").also { check(it in 0 until index) }
            val identity = item.stringOrNull("sha")?.let { UploadIdentity(item.getLong("bytes"), it) }
            UploadEntry(Uri.parse(item.getString("source")), item.getString("name"), parent, identity,
                UploadReceipt.valueOf(item.getString("receipt")), item.stringOrNull("folder"))
        }
        return DurableUpload(data.getString("owner"), Folder(data.getString("target"), data.getString("target_name")),
            data.getString("title"), uris("sources"), entries, uris("owned").toSet(), data.getString("id"),
            data.getLong("started"), data.optBoolean("backup"))
    }

    private companion object { val lock = Any() }
}
