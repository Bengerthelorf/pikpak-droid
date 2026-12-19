package com.snaix.pikpak.transfer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.cloud.safeFileName
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.drive.CloudFolderPicker
import com.snaix.pikpak.drive.CloudFolderSelection
import com.snaix.pikpak.workspace.CloudModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object IncomingFiles {
    data class Selection(val uris: List<Uri>)
    data class File(val uri: Uri, val name: String, val size: Long?)
    private const val MAX_FILES = 50

    fun parse(intent: Intent): Selection? {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return null
        val clip = intent.clipData
        val streamed = intent.hasExtra(Intent.EXTRA_STREAM)
        if (!streamed && intent.action == Intent.ACTION_SEND &&
            (clip == null || (0 until clip.itemCount).none {
                clip.getItemAt(it).uri?.scheme in setOf(ContentResolver.SCHEME_CONTENT, ContentResolver.SCHEME_FILE)
            })) return null
        require(clip == null || clip.itemCount <= MAX_FILES)
        val explicit = if (!streamed) emptyList() else {
            @Suppress("DEPRECATION")
            if (intent.action == Intent.ACTION_SEND) listOf(requireNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)))
            else requireNotNull(intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        }
        val clipped = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull {
            clip.getItemAt(it).uri?.takeIf { uri -> uri.scheme in setOf(ContentResolver.SCHEME_CONTENT, ContentResolver.SCHEME_FILE) }
        }
        if (intent.action == Intent.ACTION_SEND && clipped.isEmpty() &&
            explicit.singleOrNull()?.scheme?.lowercase() in setOf("http", "https", "magnet")) return null
        require(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        require(explicit.size <= MAX_FILES)
        val chosen = (explicit + clipped).distinct()
        require(chosen.size in 1..MAX_FILES && (intent.action != Intent.ACTION_SEND || chosen.size == 1))
        require(chosen.all { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() &&
            it.fragment == null && it.toString().length <= 8_192 })
        return Selection(chosen)
    }

    fun granted(context: Context, uri: Uri): Boolean =
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    fun read(context: Context, selection: Selection, checkpoint: () -> Unit = {}): List<File> =
        selection.uris.map { uri ->
            checkpoint()
            if (!granted(context, uri)) throw UploadSourceUnavailable()
            val resolver = context.contentResolver
            if (resolver.getType(uri) == DocumentsContract.Document.MIME_TYPE_DIR) throw UploadSourceUnavailable()
            val metadata = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !cursor.isNull(it) }
                        ?.let(cursor::getString)?.takeIf(String::isNotBlank) ?: return@use null
                    val size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }
                        ?.let(cursor::getLong)?.takeIf { it >= 0 }
                    File(uri, safeFileName(name), size)
                } ?: throw UploadSourceUnavailable()
            // Some providers leave stale metadata visible after the backing file disappears.
            resolver.openInputStream(uri)?.close() ?: throw UploadSourceUnavailable()
            metadata
        }
}

internal fun MainActivity.previewIncomingFiles(
    selection: IncomingFiles.Selection, session: TransferSession, model: CloudModel, actions: CloudActions,
    latest: () -> Boolean, handled: () -> Unit,
) {
    fun current() = latest() && !appLocked && !isFinishing && !isDestroyed && session == model.transferSession() &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    lifecycleScope.launch {
        val files = try {
            withContext(Dispatchers.IO) { IncomingFiles.read(this@previewIncomingFiles, selection) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (current()) {
                handled()
                model.notice = getString(R.string.upload_share_unavailable)
            }
            return@launch
        }
        if (!current()) return@launch
        fun preview(folder: Folder, path: String) {
            if (!current()) return
            val body = buildString {
                appendLine(getString(R.string.upload_share_destination, path))
                appendLine()
                files.forEach { file ->
                    appendLine(file.name + (file.size?.let { "  (${readableBytes(it)})" } ?: ""))
                }
            }.trimEnd()
            actions.show(AlertDialog.Builder(this@previewIncomingFiles).setTitle(R.string.upload_share_title).setMessage(body)
                .setNegativeButton(R.string.ui_cancel, null)
                .setNeutralButton(R.string.upload_share_choose_target) { _, _ ->
                    if (!current()) return@setNeutralButton
                    actions.show(CloudFolderPicker(this@previewIncomingFiles, getString(R.string.upload_share_choose_target),
                        CloudFolderSelection.Destination(getString(R.string.upload_share_title), emptySet()) { chosen ->
                            preview(chosen, chosen.name)
                        }, model::readDriveFolder, model::readCachedDriveFolder, ::current).dialog)
                }
                .setPositiveButton(R.string.upload_share_confirm) { _, _ ->
                    if (current()) model.uploadShared(files, folder, session)
                }.create())
        }
        handled()
        val route = model.currentFolderRoute()
        val root = getString(R.string.ui_cloud_drive)
        preview(route?.folders?.lastOrNull() ?: Folder("", root), route?.details(root) ?: root)
    }
}
