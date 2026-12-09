package com.snaix.pikpak

import android.net.Uri

internal data class TransferKey(val accountScope: String, val tab: TaskTab, val id: String)
internal data class TransferSession(val accountScope: String, val generation: String)
internal enum class TransferPauseReason { User, Playback, Recovered, AccessLost, DestinationUnverified, NoSpace }
internal enum class TransferAction { Pause, Resume, Retry, Cancel, Prioritize }

internal data class TransferOutput(val fileId: String, val uri: Uri, val bytes: Long)
internal data class TransferSnapshot(
    val key: TransferKey,
    val status: TransferStatus,
    val pauseReason: TransferPauseReason?,
    val destination: Uri?,
)

internal fun LocalTransfer.allows(action: TransferAction): Boolean {
    if (!canControl || tab == TaskTab.Cloud) return false
    if (action == TransferAction.Cancel) return status != TransferStatus.Cancelling
    if (action == TransferAction.Prioritize) return status == TransferStatus.Queued
    if (tab == TaskTab.Upload) return action == TransferAction.Resume &&
        status == TransferStatus.Paused && pauseReason == TransferPauseReason.Recovered
    if (tab != TaskTab.Download) return false
    return when (action) {
        TransferAction.Pause -> status == TransferStatus.Queued || status == TransferStatus.Running ||
            (status in setOf(TransferStatus.Paused, TransferStatus.Pausing) && pauseReason == TransferPauseReason.Playback)
        TransferAction.Resume -> status == TransferStatus.Paused &&
            pauseReason !in setOf(TransferPauseReason.AccessLost, TransferPauseReason.DestinationUnverified)
        TransferAction.Retry -> status == TransferStatus.Failed
        TransferAction.Cancel, TransferAction.Prioritize -> false
    }
}
