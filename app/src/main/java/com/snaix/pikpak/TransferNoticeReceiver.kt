package com.snaix.pikpak

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.snaix.pikpak.transfer.*

internal data class TransferNoticeCommand(
    val key: TransferKey, val session: TransferSession, val revision: Long, val action: TransferAction,
) {
    fun matches(item: LocalTransfer): Boolean = item.id == key.id && item.tab == key.tab &&
        item.controlRevision == revision && item.allows(action)

    fun intent(context: Context): PendingIntent {
        val request = Intent(context, TransferNoticeReceiver::class.java).setAction(CONTROL)
            .setData(Uri.Builder().scheme("pikpak-transfer").authority("control")
                .appendPath(session.generation).appendPath(key.accountScope).appendPath(key.id)
                .appendPath(revision.toString()).appendPath(action.name).build())
        return PendingIntent.getBroadcast(context, 0, request, PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        private const val CONTROL = "com.snaix.pikpak.TRANSFER_NOTICE_CONTROL"

        fun forNotice(ref: TransferRef, item: LocalTransfer): TransferNoticeCommand? {
            val generation = ref.generation ?: return null
            if (ref.tab != TaskTab.Download || item.tab != ref.tab || item.id != ref.id) return null
            val action = when {
                item.status == TransferStatus.Paused && item.pauseReason == TransferPauseReason.Playback ->
                    TransferAction.Pause.takeIf(item::allows)
                item.allows(TransferAction.Resume) -> TransferAction.Resume
                item.allows(TransferAction.Pause) -> TransferAction.Pause
                else -> null
            } ?: return null
            return TransferNoticeCommand(TransferKey(ref.owner, ref.tab, ref.id),
                TransferSession(ref.owner, generation), item.controlRevision, action)
        }

        fun read(intent: Intent): TransferNoticeCommand? {
            if (intent.action != CONTROL) return null
            val data = intent.data ?: return null
            if (data.scheme != "pikpak-transfer" || data.authority != "control") return null
            val parts = data.pathSegments
            if (parts.size != 5) return null
            val (generation, owner, task, revision, operation) = parts
            val epoch = revision.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val action = when (operation) {
                TransferAction.Pause.name -> TransferAction.Pause
                TransferAction.Resume.name -> TransferAction.Resume
                else -> return null
            }
            return TransferNoticeCommand(TransferKey(owner, TaskTab.Download, task), TransferSession(owner, generation), epoch, action)
        }
    }
}

class TransferNoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = TransferNoticeCommand.read(intent) ?: return
        val policy = TransferNoticePolicy.read(context)
        if (policy.appLockEnabled || policy.deviceLocked || !policy.notificationsAllowed) return
        val app = context.applicationContext as? DroidApplication ?: return
        app.cloudModel.controlFromTransferNotice(command)
    }
}
