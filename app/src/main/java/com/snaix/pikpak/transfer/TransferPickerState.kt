package com.snaix.pikpak.transfer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.util.AtomicFile
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class PickerKind(val write: Boolean = false) {
    Upload, UploadTree, Save(true), SaveTree(true), RestoreAccess(true), Torrent, Archive, Extract(true),
}

/** The request and returned URIs can both exceed a saved-state transaction. Pass only an opaque key. */
internal class TransferPickerState private constructor(private val directory: File, val key: String) {
    data class Zip(val source: Uri, val staged: String, val size: Long, val paths: Set<String>, val name: String)
    data class Selection(
        val kind: PickerKind,
        val uris: List<Uri>,
        val target: Folder? = null,
        val files: List<CloudFile> = emptyList(),
        val access: TransferKey? = null,
        val zip: Zip? = null,
    ) {
        fun granted(context: Context): Boolean {
            fun allowed(uri: Uri, write: Boolean) = uri.scheme == "content" && context.checkUriPermission(
                uri, Process.myPid(), Process.myUid(),
                if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ) == PackageManager.PERMISSION_GRANTED
            return uris.all { allowed(it, kind.write) } && (zip == null || allowed(zip.source, false))
        }
    }

    private val request = File(directory, "transfer-picker-$key.json")
    private val result = File(directory, "transfer-picker-$key-result.json")
    val returned get() = result.isFile

    fun save(
        stamp: AccountSession, kind: PickerKind, target: Folder? = null,
        files: List<CloudFile> = emptyList(), access: TransferKey? = null, zip: Zip? = null,
    ) {
        val value = JSONObject().put("kind", kind.name).put("account", stamp.account.dataScope).put("restore", stamp.restoreId)
        target?.let { value.put("id", it.id).put("name", it.name) }
        access?.let {
            require(it.accountScope == stamp.account.dataScope && it.tab == TaskTab.Download)
            value.put("task", it.id)
        }
        if (files.isNotEmpty()) value.put("files", encodeTransferFiles(files))
        zip?.let {
            value.put("source", it.source.toString()).put("staged", it.staged).put("size", it.size)
                .put("paths", JSONArray(it.paths)).put("name", it.name)
        }
        writeAtomic(request, value)
    }

    fun receive(kind: PickerKind, uris: List<Uri>) {
        require(uris.isNotEmpty() && (kind == PickerKind.Upload || uris.size == 1))
        writeAtomic(result, JSONObject().put("kind", kind.name).put("uris", JSONArray(uris.map(Uri::toString))))
    }

    private fun requestFor(stamp: AccountSession): JSONObject {
        val draft = checkNotNull(readAtomic(request))
        if (draft.getString("restore") != stamp.restoreId || draft.getString("account") != stamp.account.dataScope)
            throw TransferOwnerChanged()
        return draft
    }

    data class Launch(val kind: PickerKind, val file: CloudFile?)

    fun launchFor(stamp: AccountSession): Launch {
        val draft = requestFor(stamp)
        val kind = PickerKind.valueOf(draft.getString("kind"))
        val file = if (kind == PickerKind.Save) decodeTransferFiles(draft.getJSONArray("files")).single() else null
        return Launch(kind, file)
    }

    // Reads are non-destructive. Wait for unlock, authentication and acceptance before clearing.
    fun read(stamp: AccountSession): Selection {
        val draft = requestFor(stamp)
        val response = checkNotNull(readAtomic(result))
        val kind = PickerKind.valueOf(draft.getString("kind"))
        require(response.getString("kind") == kind.name)
        val items = response.getJSONArray("uris")
        val uris = List(items.length()) { Uri.parse(items.getString(it)) }
        require(uris.isNotEmpty() && (kind == PickerKind.Upload || uris.size == 1))
        val selection = Selection(kind, uris)
        return when (kind) {
            PickerKind.Upload, PickerKind.UploadTree -> selection.copy(target = Folder(draft.getString("id"), draft.getString("name")))
            PickerKind.Save, PickerKind.SaveTree -> selection.copy(files = decodeTransferFiles(draft.getJSONArray("files")).also {
                require(it.isNotEmpty() && (kind == PickerKind.SaveTree || it.size == 1))
            })
            PickerKind.RestoreAccess -> selection.copy(access = TransferKey(stamp.account.dataScope, TaskTab.Download, draft.getString("task")))
            PickerKind.Extract -> {
                val paths = draft.getJSONArray("paths")
                selection.copy(zip = Zip(Uri.parse(draft.getString("source")), draft.getString("staged"), draft.getLong("size"),
                    List(paths.length()) { paths.getString(it) }.toSet(), draft.getString("name")))
            }
            PickerKind.Torrent, PickerKind.Archive -> selection
        }
    }

    fun saveInstanceState(state: Bundle) = state.putString(STATE_KEY, key)

    fun clear(keepArchive: Boolean = false) {
        if (!keepArchive) runCatching { readAtomic(request)?.optString("staged") }.getOrNull()?.let {
            LocalZip.discard(directory, it)
        }
        AtomicFile(request).delete()
        AtomicFile(result).delete()
    }

    companion object {
        private const val STATE_KEY = "transfer_picker_id"
        private const val DRAFT_LIFETIME_MS = 7L * 24 * 60 * 60 * 1000
        private val draftFile = Regex("transfer-picker-([0-9a-f-]{36})(?:-result)?[.]json(?:[.](?:bak|new))?")

        /** A killed task may never receive a final ActivityResult or onCleared callback. */
        fun prune(directory: File, now: Long = System.currentTimeMillis()) {
            val cutoff = now - DRAFT_LIFETIME_MS
            directory.listFiles()?.asSequence()
                ?.mapNotNull { file -> draftFile.matchEntire(file.name)?.groupValues?.get(1)?.let { it to file } }
                ?.groupBy({ it.first }, { it.second })
                ?.forEach { (id, files) ->
                    if (files.all { it.lastModified() < cutoff }) TransferPickerState(directory, id).clear()
                }
        }

        fun create(directory: File) = TransferPickerState(directory, UUID.randomUUID().toString())
        fun restore(directory: File, state: Bundle?): TransferPickerState? = state?.getString(STATE_KEY)
            ?.takeIf { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
            ?.let { TransferPickerState(directory, it) }
    }
}
