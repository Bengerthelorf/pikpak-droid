package com.snaix.pikpak.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.drive.preview.digestKey

internal data class OfflineDownload(
    val fileId: String,
    val name: String,
    val uri: Uri,
    val bytes: Long,
    val audio: Boolean,
    val hasGrant: Boolean,
) {
    fun canOpen(resolver: ContentResolver): Boolean = hasGrant && runCatching {
        resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.length < 0 || descriptor.length == bytes
        } == true
    }.getOrDefault(false)
}

internal fun mediaCategory(id: String, name: String): FileCategory? =
    CloudFile(id, name, folder = false).category.takeIf { it == FileCategory.Video || it == FileCategory.Audio }

internal fun withinDownloadTree(tree: Uri, document: Uri): Boolean =
    document.scheme == ContentResolver.SCHEME_CONTENT && tree.authority == document.authority &&
        document.encodedQuery == null && document.fragment == null && runCatching {
            DocumentsContract.getTreeDocumentId(tree) == DocumentsContract.getTreeDocumentId(document) &&
                DocumentsContract.getDocumentId(document).isNotEmpty()
        }.getOrDefault(false)

internal class OfflinePositions(context: Context, owner: String) {
    private val positions = context.getSharedPreferences(preferences(owner), Context.MODE_PRIVATE)

    fun read(id: String): Long = positions.getLong(digestKey(id), 0L)

    fun write(id: String, position: Long, ended: Boolean) {
        positions.edit().putLong(digestKey(id), if (ended) 0L else position.coerceAtLeast(0L)).apply()
    }

    companion object {
        private fun preferences(owner: String) = "offline-positions-${digestKey(owner)}"
        fun forget(context: Context, owner: String) { context.deleteSharedPreferences(preferences(owner)) }
    }
}
