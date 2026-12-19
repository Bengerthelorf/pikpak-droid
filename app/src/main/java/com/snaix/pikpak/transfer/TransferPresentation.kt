package com.snaix.pikpak.transfer

import android.text.format.DateUtils
import com.snaix.pikpak.R
import com.snaix.pikpak.TransferNotice
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.detailText
import com.snaix.pikpak.settings.appString
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject

/** Sample only bytes sent or received for the current network operation. */
internal class TransferRate {
    private var baseline: TransferProgress? = null
    private var at = 0L
    private var rate: Long? = null

    fun sample(p: TransferProgress, now: Long): Long? {
        val previous = baseline
        val network = p.stage == TransferStage.Uploading || p.stage == TransferStage.Downloading
        if (!network || previous == null || p.stage != previous.stage || p.currentFile != previous.currentFile ||
            p.completed != previous.completed || p.bytes < previous.bytes) {
            rate = null
        } else {
            val interval = now - at
            if (interval < 1000) return rate
            rate = ((p.bytes - previous.bytes) * 1000.0 / interval).toLong()
        }
        at = now
        baseline = p
        return rate
    }
}

internal fun LocalTransfer.rateText(separator: String = " · "): String? = bytesPerSecond?.takeIf { status == TransferStatus.Running }?.let { rate ->
    val total = progress.byteTotal
    val eta = if (rate > 0 && total != null && total > progress.bytes)
        appString(R.string.transfer_remaining, DateUtils.formatElapsedTime((total - progress.bytes - 1) / rate + 1)) else null
    listOfNotNull(appString(R.string.transfer_speed, readableBytes(rate)), eta).joinToString(separator)
}

internal fun LocalTransfer.percent(): Int? {
    if (status != TransferStatus.Running || progress.stage == TransferStage.Preparing ||
        progress.stage == TransferStage.Finishing) return null
    return progress.byteTotal?.takeIf { it > 0 }
        ?.let { (progress.bytes * 100.0 / it).toInt().coerceIn(0, 100) }
}

internal fun LocalTransfer.notice(): TransferNotice {
    val p = progress
    val stage = p.stage
    val running = status == TransferStatus.Running
    val network = stage == TransferStage.Uploading || stage == TransferStage.Downloading
    val percent = percent()
    val shortState = when {
        status == TransferStatus.Pausing -> R.string.transfer_short_pausing
        status == TransferStatus.Cancelling -> R.string.transfer_short_stopping
        !running -> R.string.transfer_short_waiting
        stage == TransferStage.Hashing -> R.string.transfer_short_hashing
        stage == TransferStage.Saving -> R.string.transfer_short_saving
        stage == TransferStage.Finishing -> R.string.transfer_short_finishing
        stage == TransferStage.Preparing -> R.string.transfer_short_preparing
        else -> null
    }
    val batchSize = p.total?.takeIf { it > 1 }
    val heading = p.currentFile?.takeIf { running && it.isNotBlank() } ?: title
    val metric = rateText()?.takeIf { running && network }
    val line = listOfNotNull(metric ?: if (running) stage.label else status.label,
        batchSize?.let { appString(R.string.transfer_short_file_count, p.completed, it) }).joinToString(" · ")
    return TransferNotice(heading, line, percent, shortState?.let { appString(it) } ?: tab.title.takeIf { percent == null })
}

internal fun LocalTransfer.detailText(): String = buildList {
    add(status.label)
    if (status == TransferStatus.Running) add(progress.stage.label)
    progress.currentFile?.let(::add)
    add(progress.total?.let { appString(R.string.ui_transfer_file_count, progress.completed, it) }
        ?: appString(R.string.ui_completed_files_unknown_total, progress.completed))
    progress.byteTotal?.let { add("${readableBytes(progress.bytes)} / ${readableBytes(it)}") }
    rateText()?.let(::add)
    failure?.let(::add)
    add(DateFormat.getDateTimeInstance().format(Date(startedAt)))
}.joinToString("\n")

internal fun JSONObject.cloudNotice(): TransferNotice {
    val running = optString("phase") == "PHASE_TYPE_RUNNING"
    val percent = optInt("progress", -1).takeIf { running && it in 0..100 }
    return TransferNotice(stringOrNull("name") ?: TaskTab.Cloud.title, taskStatusText(), percent,
        appString(R.string.transfer_short_syncing).takeIf { running && percent == null })
}

internal fun JSONObject.taskStatusText(): String = when (optString("phase")) {
    "PHASE_TYPE_COMPLETE" -> appString(R.string.ui_completed)
    "PHASE_TYPE_RUNNING" -> optInt("progress", -1).takeIf { it in 0..100 }?.let { appString(R.string.ui_cloud_download_progress, it) }
        ?: appString(R.string.model_stage_downloading)
    "PHASE_TYPE_PENDING" -> appString(R.string.ui_waiting)
    "PHASE_TYPE_PAUSED" -> appString(R.string.ui_paused)
    "PHASE_TYPE_ERROR" -> stringOrNull("message") ?: appString(R.string.ui_failed)
    else -> appString(R.string.ui_waiting_for_status)
}

internal fun JSONObject.taskDetailText(): String = buildList {
    add(taskStatusText())
    optLong("file_size").takeIf { it > 0 }?.let { add(readableBytes(it)) }
    optJSONObject("reference_resource")?.stringOrNull("name")?.let(::add)
}.joinToString("\n")
