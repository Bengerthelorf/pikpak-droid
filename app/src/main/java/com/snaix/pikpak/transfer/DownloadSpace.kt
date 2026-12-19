package com.snaix.pikpak.transfer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.settings.appString
import java.io.File
import java.util.UUID

internal data class DownloadVolume(val device: Long, val free: Long, val storageUuid: UUID? = null)

internal data class DownloadSpace(
    val staging: DownloadVolume?,
    val target: DownloadVolume?,
    val stagingPeak: Long?,
    val targetBytes: Long?,
) {
    val sharedVolume = staging != null && target != null && (
        staging.device == target.device || (staging.storageUuid != null && staging.storageUuid == target.storageUuid)
    )
    val sharedPeak: Long? = if (stagingPeak != null && targetBytes != null) saturatedAdd(stagingPeak, targetBytes) else null
    val insufficient: Boolean
        get() = if (sharedVolume) {
            val free = minOf(requireNotNull(staging).free, requireNotNull(target).free)
            maxOf(sharedPeak ?: 0, stagingPeak ?: 0, targetBytes ?: 0) > free
        } else {
            (staging != null && stagingPeak != null && stagingPeak > staging.free) ||
                (target != null && targetBytes != null && targetBytes > target.free)
        }
}

private fun saturatedAdd(left: Long, right: Long): Long =
    if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

internal class DownloadStorage(private val context: Context) {
    fun check(files: List<CloudFile>, uri: Uri?, tree: Boolean, stageRoot: File = context.noBackupFilesDir,
        staged: Long = 0, workers: Int = 1): DownloadSpace {
        val sizes = files.filterNot(CloudFile::folder).map { it.fileSize?.takeIf { size -> size <= Long.MAX_VALUE.toULong() }?.toLong() }
        val known = files.none(CloudFile::folder) && sizes.all { it != null }
        val peak = sizes.filterNotNull().sortedDescending().take(workers).fold(0L, ::saturatedAdd)
        // An SAF provider can keep its old content in place until writing finishes.
        val total = if (known) sizes.filterNotNull().fold(0L, ::saturatedAdd) else null
        return DownloadSpace(volume(stageRoot), uri?.let { targetVolume(it, tree) },
            peak.takeIf { known || it > 0 }?.let { (it - staged).coerceAtLeast(0) }, total)
    }

    private fun volume(path: File): DownloadVolume? = runCatching {
        val existing = generateSequence(path) { it.parentFile }.first { it.exists() }
        val manager = context.getSystemService(StorageManager::class.java)
        DownloadVolume(Os.stat(existing.path).st_dev, existing.usableSpace,
            runCatching { manager.getUuidForPath(existing) }.getOrNull())
    }.getOrNull()

    private fun targetVolume(uri: Uri, tree: Boolean): DownloadVolume? {
        if (uri.scheme == "file") return uri.path?.let { volume(File(it)) }
        if (Build.VERSION.SDK_INT < 30 || uri.authority != "com.android.externalstorage.documents") return null
        return runCatching {
            val id = if (tree) DocumentsContract.getTreeDocumentId(uri) else DocumentsContract.getDocumentId(uri)
            val prefix = id.substringBefore(':')
            val manager = context.getSystemService(StorageManager::class.java)
            val volume = manager.storageVolumes.firstOrNull {
                if (prefix.equals("primary", true)) it.isPrimary else prefix.equals(it.uuid, true)
            }
            volume?.directory?.takeIf(File::isDirectory)?.let(::volume)
        }.getOrNull()
    }
}

internal class TransferSpaceExhausted : Exception(appString(R.string.transfer_space_exhausted))
internal class TransferDestinationUnverified : Exception(appString(R.string.transfer_destination_unverified))
internal class TransferAccessLost : Exception(appString(R.string.model_location_access_lost))

internal fun Throwable.isOutOfTransferSpace(): Boolean = generateSequence(this) { it.cause }.any {
    it is TransferSpaceExhausted || (it is ErrnoException && it.errno == OsConstants.ENOSPC) ||
        it.message?.contains("ENOSPC", ignoreCase = true) == true ||
        it.message?.contains("No space left on device", ignoreCase = true) == true
}
