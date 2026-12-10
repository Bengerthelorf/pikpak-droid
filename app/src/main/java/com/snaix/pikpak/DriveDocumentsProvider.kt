package com.snaix.pikpak

import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.webkit.MimeTypeMap
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.*
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal class DriveDocumentAccess(private val app: DroidApplication) {
    private val prefs = app.getSharedPreferences("drive_document_access", 0)
    @Volatile private var setting = Setting(prefs.getBoolean("enabled", false), 0)
    private data class Setting(val enabled: Boolean, val revision: Long)
    val enabled get() = setting.enabled
    private val main = Handler(Looper.getMainLooper())
    val authority = "${app.packageName}.documents"
    private val key = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "HmacSHA256")

    init {
        CoroutineScope(Dispatchers.Main.immediate).launch {
            launch { app.accounts.current.collect { publishRoots() } }
            launch { app.appPrivacy.state.collect { publishRoots() } }
        }
    }

    @Synchronized fun setEnabled(value: Boolean): Boolean {
        if (!prefs.edit().putBoolean("enabled", value).commit()) return false
        if (setting.enabled != value) setting = Setting(value, setting.revision + 1)
        publishRoots()
        return true
    }

    private fun publishRoots() = app.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null)

    data class Lease(val account: AccountSession, val settingRevision: Long, val privacyEpoch: Long)
    data class Entry(val type: Char, val id: String) {
        val folder get() = type != 'f'
    }

    fun lease(prepareAccount: Boolean = false): Lease? {
        val currentSetting = setting
        val privacy = app.appPrivacy
        if (!currentSetting.enabled || privacy.state.value.locked) return null
        val session = app.accounts.current.value
        if (session == null) {
            if (prepareAccount && app.activeCloudModel == null) main.post {
                if (enabled && !app.appPrivacy.state.value.locked) app.cloudModel
            }
            return null
        }
        return Lease(session, currentSetting.revision, privacy.accessEpoch).takeIf(::valid)
    }

    fun valid(lease: Lease): Boolean =
        setting.let { it.enabled && it.revision == lease.settingRevision } &&
            app.accounts.isCurrent(lease.account) && !app.appPrivacy.state.value.locked &&
            app.appPrivacy.accessEpoch == lease.privacyEpoch

    fun encode(lease: Lease, entry: Entry): String {
        val payload = "${entry.type}${entry.id}".toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(payload, B64) + "." + Base64.encodeToString(sign(lease, payload), B64)
    }

    fun decode(lease: Lease, documentId: String): Entry? {
        if (documentId.length !in 45..400) return null
        val pieces = documentId.split('.', limit = 2)
        if (pieces.size != 2) return null
        val payload = runCatching { Base64.decode(pieces[0], B64) }.getOrNull() ?: return null
        val signature = runCatching { Base64.decode(pieces[1], B64) }.getOrNull() ?: return null
        if (Base64.encodeToString(payload, B64) != pieces[0] || Base64.encodeToString(signature, B64) != pieces[1]) return null
        if (!MessageDigest.isEqual(signature, sign(lease, payload))) return null
        val value = payload.toString(Charsets.UTF_8)
        val type = value.firstOrNull() ?: return null
        val id = value.drop(1)
        return Entry(type, id).takeIf { (type == 'r' && id.isEmpty()) || (type in "df" && safeId(id)) }
    }

    private fun sign(lease: Lease, payload: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(key)
        update("${lease.account.generation}/${lease.settingRevision}/${lease.privacyEpoch}/".toByteArray(Charsets.UTF_8))
        doFinal(payload)
    }

    companion object {
        private const val B64 = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        private val ID = Regex("[a-zA-Z0-9_-]{1,256}")
        fun safeId(id: String) = ID.matches(id)
    }
}

class DriveDocumentsProvider : DocumentsProvider() {
    private val app get() = requireNotNull(context).applicationContext as DroidApplication
    private val access get() = app.driveDocuments
    private val slots = Semaphore(2)
    private val thread by lazy { HandlerThread("drive-document-reads").apply { start() } }
    private val staging by lazy {
        File(app.cacheDir, "drive-document-reads").apply {
            listFiles()?.forEach(File::delete)
            check(isDirectory || mkdirs())
        }
    }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: ROOT_COLUMNS).apply {
        val lease = access.lease(prepareAccount = true) ?: return@apply
        val title = app.getString(R.string.app_name)
        val root = access.encode(lease, DriveDocumentAccess.Entry('r', ""))
        append(mapOf(Root.COLUMN_ROOT_ID to root, Root.COLUMN_DOCUMENT_ID to root,
            Root.COLUMN_TITLE to title, Root.COLUMN_ICON to R.mipmap.ic_launcher,
            Root.COLUMN_FLAGS to 0, Root.COLUMN_MIME_TYPES to "*/*"))
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        resolve(documentId) { lease, entry, gateway ->
            val title = app.getString(R.string.ui_cloud_drive)
            val file = if (entry.type == 'r') CloudFile("", title, true) else readFile(gateway, entry)
            requireLive(lease)
            MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply { addFile(documentId, file) }
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        resolve(parentDocumentId) { lease, parent, gateway ->
            if (!parent.folder) unavailable()
            if (parent.type != 'r') readFile(gateway, parent)
            val files = listFolder(gateway, parent.id)
            requireLive(lease)
            MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
                files.asSequence().filter { DriveDocumentAccess.safeId(it.id) && (it.folder || supportedSize(it) != null) }
                    .distinctBy(CloudFile::id).forEach { file ->
                        val entry = DriveDocumentAccess.Entry(if (file.folder) 'd' else 'f', file.id)
                        addFile(access.encode(lease, entry), file)
                    }
            }
        }

    // Only a grant for the selected file is supported. No delegated tree traversal.
    override fun isChildDocument(parentDocumentId: String, documentId: String) = false

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only document provider")
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        val uri = DocumentsContract.buildDocumentUri(access.authority, documentId)
        fun granted() = uid == Process.myUid() || app.checkUriPermission(uri, pid, uid,
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        if (!granted()) throw SecurityException("Document grant is required")
        return resolve(documentId) { lease, entry, gateway ->
            if (entry.folder) unavailable()
            fun checkpoint() {
                signal?.throwIfCanceled()
                requireLive(lease)
                if (!granted()) throw SecurityException("Document grant has expired")
            }
            checkpoint()
            if (!slots.tryAcquire()) unavailable()
            var reader: RandomAccessFile? = null
            var temporary: File? = null
            var handedOff = false
            try {
                val file = readFile(gateway, entry)
                val size = supportedSize(file) ?: unavailable()
                val response = gateway.call("links", "id" to file.id) as? JSONObject ?: unavailable()
                val download = httpsUri(response.stringOrNull("download")) ?: unavailable()
                checkpoint()
                val output = File.createTempFile("read-", ".part", staging).also { temporary = it }
                copyDocument(download, output, size, signal, ::checkpoint)
                checkpoint()
                val opened = RandomAccessFile(output, "r").also { reader = it }
                if (!output.delete()) unavailable()
                val handler = Handler(thread.looper)
                val callback = DriveDocumentDescriptor(opened, handler, { access.valid(lease) && granted() }) {
                    slots.release()
                }
                val storage = app.getSystemService(StorageManager::class.java)
                val result = storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
                try {
                    checkpoint()
                } catch (error: Exception) {
                    handedOff = true
                    result.close()
                    throw error
                }
                handedOff = true
                callback.watchGrant()
                result
            } finally {
                if (!handedOff) {
                    try { reader?.close() } finally { slots.release() }
                }
                temporary?.delete()
            }
        }
    }

    private fun <T> resolve(documentId: String, block: (DriveDocumentAccess.Lease, DriveDocumentAccess.Entry, Gateway) -> T): T {
        val lease = access.lease() ?: unavailable()
        val entry = access.decode(lease, documentId) ?: unavailable()
        return try {
            requireLive(lease)
            block(lease, entry, CloudApi(app, app.accounts).boundTo(lease.account))
        } catch (error: OperationCanceledException) {
            throw error
        } catch (error: SecurityException) {
            throw error
        } catch (_: Exception) {
            unavailable()
        }
    }

    private fun requireLive(lease: DriveDocumentAccess.Lease) {
        if (!access.valid(lease)) unavailable()
    }

    private fun readFile(gateway: Gateway, entry: DriveDocumentAccess.Entry): CloudFile {
        val value = gateway.call("info", "id" to entry.id) as? JSONObject ?: unavailable()
        if (value.stringOrNull("id")?.let { it != entry.id } == true || value.optBoolean("trashed")) unavailable()
        val parent = value.stringOrNull("parent_id").orEmpty()
        if (parent.isNotEmpty() && !DriveDocumentAccess.safeId(parent)) unavailable()
        return listFolder(gateway, parent).firstOrNull {
            it.id == entry.id && it.folder == entry.folder
        } ?: unavailable()
    }

    private fun listFolder(gateway: Gateway, parent: String) =
        (gateway.call("files", "parent" to parent) as? JSONArray ?: unavailable()).files()

    private fun MatrixCursor.addFile(id: String, file: CloudFile) {
        val mime = if (file.folder) Document.MIME_TYPE_DIR else MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        append(mapOf(Document.COLUMN_DOCUMENT_ID to id, Document.COLUMN_DISPLAY_NAME to file.name,
            Document.COLUMN_MIME_TYPE to mime, Document.COLUMN_FLAGS to 0,
            Document.COLUMN_SIZE to supportedSize(file)?.takeUnless { file.folder },
            Document.COLUMN_LAST_MODIFIED to file.modifiedAt?.toEpochMilli()))
    }

    private fun MatrixCursor.append(values: Map<String, Any?>) {
        addRow(columnNames.map(values::get).toTypedArray())
    }

    private companion object {
        private const val MAX_BYTES = 32L * 1024 * 1024
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_MIME_TYPES)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        private fun supportedSize(file: CloudFile) = file.fileSize?.takeIf { it <= MAX_BYTES.toULong() }?.toLong()
        private fun unavailable(): Nothing = throw FileNotFoundException("Cloud document unavailable")
    }
}

internal class DriveDocumentDescriptor(
    private val file: RandomAccessFile,
    private val handler: Handler,
    private val allowed: () -> Boolean,
    private val releasedSlot: () -> Unit,
) : ProxyFileDescriptorCallback() {
    private val closed = AtomicBoolean(false)
    private val monitor = object : Runnable {
        override fun run() {
            if (closed.get()) return
            if (!allowed()) onRelease()
            else watchGrant()
        }
    }

    fun watchGrant() { handler.postDelayed(monitor, 1_500L) }

    private fun checkRead() {
        if (closed.get() || !allowed()) throw ErrnoException("read", OsConstants.EACCES)
    }

    override fun onGetSize(): Long {
        checkRead()
        return file.length()
    }

    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        checkRead()
        if (offset < 0 || size < 0 || size > data.size) throw ErrnoException("read", OsConstants.EINVAL)
        if (offset >= file.length()) return 0
        file.seek(offset)
        val count = file.read(data, 0, size).coerceAtLeast(0)
        checkRead()
        return count
    }

    override fun onRelease() {
        if (closed.compareAndSet(false, true)) {
            handler.removeCallbacks(monitor)
            try { file.close() } finally { releasedSlot() }
        }
    }
}

internal fun copyDocument(source: Uri, output: File, size: Long, signal: CancellationSignal?, checkpoint: () -> Unit) {
    val deadline = SystemClock.elapsedRealtime() + 30_000
    var uri = URI.create(source.toString())
    repeat(5) {
        checkpoint()
        if (httpsUri(uri.toString()) == null) throw FileNotFoundException()
        val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtMost(5_000L).toInt()
        if (remaining <= 0) throw FileNotFoundException()
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            signal?.setOnCancelListener { connection.disconnect() }
            checkpoint()
            connection.instanceFollowRedirects = false
            connection.connectTimeout = remaining
            connection.readTimeout = remaining
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status in setOf(301, 302, 303, 307, 308)) {
                uri = uri.resolve(connection.getHeaderField("Location") ?: throw FileNotFoundException())
            } else {
                if (status != 200 || connection.contentLengthLong.let { it >= 0 && it != size }) throw FileNotFoundException()
                connection.inputStream.use { input ->
                    output.outputStream().use { sink ->
                        val buffer = ByteArray(64 * 1024)
                        var count = 0L
                        while (true) {
                            checkpoint()
                            if (SystemClock.elapsedRealtime() >= deadline) throw FileNotFoundException()
                            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), size - count + 1).toInt())
                            if (read < 0) break
                            count += read
                            if (count > size) throw FileNotFoundException()
                            sink.write(buffer, 0, read)
                        }
                        if (count != size) throw FileNotFoundException()
                    }
                }
                return
            }
        } catch (error: java.io.IOException) {
            signal?.throwIfCanceled()
            throw error
        } finally {
            signal?.setOnCancelListener(null)
            connection.disconnect()
        }
    }
    throw FileNotFoundException()
}
