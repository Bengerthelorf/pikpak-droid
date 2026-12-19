package com.snaix.pikpak.workspace

import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.Choice
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.drive.preview.PreviewFile
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.transfer.*
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.dp
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject

internal class WorkspaceTasks(
    val root: View,
    scope: CoroutineScope,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    private val pager = root.findViewById<ViewPager2>(R.id.workspace_task_pager)
    private val rowAdapters = TaskTab.entries.map { WorkspaceAdapter(scope, model.previews) }
    private val downloads = LocalTab(TaskTab.Download)
    private val uploads = LocalTab(TaskTab.Upload)
    private var cloudSnapshot: List<JSONObject>? = null
    private var cloudError: String? = null
    private var cloudThumbnails = false
    private var cloudRefreshing = false
    private var cloudRefresh: SwipeRefreshLayout? = null
    private val pageChange = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) = model.selectTaskTab(TaskTab.entries[position])
    }
    private val tabs = root.findViewById<TabLayout>(R.id.workspace_task_tabs).apply { seslSetSubTabStyle() }
    private val mediator: TabLayoutMediator

    init {
        pager.offscreenPageLimit = TaskTab.entries.lastIndex
        pager.adapter = Pages()
        pager.setCurrentItem(model.taskTab.ordinal, false)
        mediator = TabLayoutMediator(tabs, pager) { tab, index ->
            val section = TaskTab.entries[index]
            val config = root.resources.configuration
            val compact = config.screenWidthDp < 360 || config.fontScale > 1.2f
            tab.text = if (compact && section == TaskTab.Cloud) appString(R.string.model_tab_cloud_short) else section.title
            tab.contentDescription = section.title
        }
        mediator.attach()
        pager.registerOnPageChangeCallback(pageChange)
    }

    fun render(
        tab: TaskTab,
        tasks: List<JSONObject>,
        transfers: List<LocalTransfer>,
        loading: Boolean,
        error: String?,
        showThumbnails: Boolean,
    ) {
        if (pager.currentItem != tab.ordinal) pager.setCurrentItem(tab.ordinal, false)
        if (cloudSnapshot !== tasks || cloudRefreshing != loading || cloudError != error || cloudThumbnails != showThumbnails) {
            cloudSnapshot = tasks
            cloudRefreshing = loading
            cloudError = error
            cloudThumbnails = showThumbnails
            cloudRefresh?.isRefreshing = loading
            rowAdapters[TaskTab.Cloud.ordinal].submit(cloudRows(tasks, loading, error, showThumbnails), incremental = true)
        }
        val session = model.transferSession()
        downloads.render(transfers, session, showThumbnails)
        uploads.render(transfers, session, showThumbnails)
    }

    fun dispose() {
        pager.unregisterOnPageChangeCallback(pageChange)
        mediator.detach()
        pager.adapter = null
    }

    private fun cloudRows(
        tasks: List<JSONObject>, loading: Boolean, error: String?, showThumbnails: Boolean,
    ) = buildList {
        if (error != null) add(WorkspaceRow(appString(R.string.ui_load_failed), error, Symbol.Info, action = actions::refresh))
        for (task in tasks) {
            val (status, icon) = when (task.optString("phase")) {
                "PHASE_TYPE_COMPLETE" -> appString(R.string.ui_completed) to Symbol.Check
                "PHASE_TYPE_RUNNING" -> appString(R.string.ui_cloud_download_progress, task.optInt("progress").coerceIn(0, 100)) to Symbol.Download
                "PHASE_TYPE_PENDING" -> appString(R.string.ui_waiting) to Symbol.Clock
                "PHASE_TYPE_ERROR" -> (task.stringOrNull("message") ?: appString(R.string.ui_failed)) to Symbol.Info
                "PHASE_TYPE_PAUSED" -> appString(R.string.ui_paused) to Symbol.Pause
                else -> appString(R.string.ui_waiting_for_status) to Symbol.Clock
            }
            val preview = if (showThumbnails) cloudTaskPreview(task) else null
            val percent = task.optInt("progress").coerceIn(0, 100).takeIf { task.optString("phase") == "PHASE_TYPE_RUNNING" }
            add(WorkspaceRow(task.optString("name").ifBlank { appString(R.string.ui_cloud_download_task) }, status, icon,
                thumbnail = preview, taskId = task.stringOrNull("id"), progress = percent) {
                actions.taskMenu(task)
            })
        }
        if (tasks.isEmpty() && !loading && error == null) {
            add(WorkspaceRow(appString(R.string.ui_no_cloud_downloads), appString(R.string.ui_add_magnet_or_url),
                Symbol.Download, emptyAction = appString(R.string.ui_new_cloud_download)) { actions.addTask() })
        }
    }

    // CloudModel replaces immutable records on each sample. Keep unchanged rows, never their old queue.
    private inner class LocalTab(private val tab: TaskTab) {
        private var records: List<LocalTransfer>? = null
        private var lastSession: TransferSession? = null
        private var thumbnails = false
        private var rows = emptyMap<String, Pair<LocalTransfer, WorkspaceRow>>()

        fun render(all: List<LocalTransfer>, session: TransferSession?, showThumbnails: Boolean) {
            val next = all.filter { it.tab == tab }
            if (lastSession != session || thumbnails != showThumbnails) rows = emptyMap()
            else if (next == records) return
            records = next
            lastSession = session
            thumbnails = showThumbnails
            val updated = mutableMapOf<String, Pair<LocalTransfer, WorkspaceRow>>()
            val items = localRows(tab, next) { record ->
                val item = rows[record.id]?.takeIf { it.first == record }
                    ?: (record to localRow(record, session, showThumbnails))
                updated[record.id] = item
                item.second
            }
            rows = updated
            rowAdapters[tab.ordinal].submit(items, incremental = true)
        }
    }

    private fun localRows(
        tab: TaskTab, records: List<LocalTransfer>, row: (LocalTransfer) -> WorkspaceRow,
    ): List<WorkspaceRow> {
        val direction = if (tab == TaskTab.Upload) Symbol.Upload else Symbol.Download
        if (records.isEmpty()) return listOf(
            if (tab == TaskTab.Upload) WorkspaceRow(appString(R.string.ui_no_uploads), appString(R.string.ui_upload_hint),
                direction, emptyAction = appString(R.string.ui_upload_to_cloud), action = actions::newUpload)
            else WorkspaceRow(appString(R.string.ui_no_device_downloads), appString(R.string.ui_device_download_hint),
                direction, emptyAction = appString(R.string.ui_open_drive)) { model.open(Page.Files) },
        )
        val ordered = records.sortedWith(compareBy<LocalTransfer> {
            when (it.status) {
                TransferStatus.Running, TransferStatus.Pausing, TransferStatus.Cancelling -> 0
                TransferStatus.Queued -> 1
                else -> 2
            }
        }.thenBy { if (it.status == TransferStatus.Queued) it.queueOrder else 0 })
        return ordered.map(row)
    }

    private fun localRow(record: LocalTransfer, session: TransferSession?, showThumbnails: Boolean): WorkspaceRow {
        val direction = if (record.tab == TaskTab.Upload) Symbol.Upload else Symbol.Download
        val progress = record.progress
        val percent = record.percent()
        val status = if (record.status == TransferStatus.Running) progress.stage.label else record.status.label
        val count = when {
            record.status == TransferStatus.Completed -> appString(R.string.ui_completed_file_count, progress.completed)
            progress.total != null -> appString(R.string.ui_transfer_file_count, progress.completed, progress.total)
            else -> appString(R.string.ui_completed_files_unknown_total, progress.completed)
        }
        val detail = listOfNotNull(status, percent?.let { "$it%" },
            count.takeUnless { progress.total == 1 && record.status == TransferStatus.Running }).joinToString(" · ")
        val currentFile = progress.currentFile?.takeIf { it != record.title && record.status == TransferStatus.Running }
        val bytes = when {
            record.status == TransferStatus.Completed -> null
            progress.byteTotal != null && progress.byteTotal > 0 ->
                "${readableBytes(progress.bytes)} / ${readableBytes(progress.byteTotal)}"
            progress.bytes > 0 -> readableBytes(progress.bytes)
            else -> null
        }
        val reason = when (record.pauseReason) {
            TransferPauseReason.Playback -> appString(R.string.transfer_paused_playback)
            TransferPauseReason.Recovered -> appString(R.string.transfer_recovered)
            TransferPauseReason.AccessLost -> appString(R.string.model_location_access_lost)
            TransferPauseReason.DestinationUnverified -> appString(R.string.transfer_destination_unverified)
            else -> null
        }
        // At large font sizes an ETA otherwise ends up under an ellipsis after the speed.
        val separator = if (root.resources.configuration.fontScale > 1.3f) "\n" else " · "
        val secondary = listOfNotNull(reason, record.failure, bytes, record.rateText(separator), currentFile)
            .joinToString(separator).takeIf(String::isNotEmpty)
        val icon = when (record.status) {
            TransferStatus.Queued -> Symbol.Clock
            TransferStatus.Running -> direction
            TransferStatus.Pausing, TransferStatus.Paused -> Symbol.Pause
            TransferStatus.Completed -> Symbol.Check
            TransferStatus.Cancelling, TransferStatus.Cancelled, TransferStatus.Failed, TransferStatus.Interrupted -> Symbol.Info
        }
        return WorkspaceRow(record.title, listOfNotNull(detail, secondary).joinToString("\n"), icon,
            taskId = "local:${record.id}", progress = percent,
            thumbnail = record.thumbnail.takeIf { showThumbnails },
            thumbnailBitmap = record.thumbnailBitmap.takeIf { showThumbnails }) {
            localMenu(record.tab, record.id, session)
        }
    }

    private fun localMenu(tab: TaskTab, id: String, session: TransferSession?) {
        if (session != model.transferSession()) return
        val record = model.localTransfers.firstOrNull { it.tab == tab && it.id == id } ?: return
        val details = { actions.transferDetails(record.tab, record.id) }
        if (!record.canControl) details() else actions.choices(record.title, buildList {
            val key = session?.let { TransferKey(it.accountScope, tab, record.id) }
            fun control(action: TransferAction) {
                if (model.transferSession() != session ||
                    model.localTransfers.none { it.tab == tab && it.id == id && it.controlRevision == record.controlRevision && it.allows(action) }) return
                if (key != null) {
                    model.controlTransfer(key, checkNotNull(session), action)
                } else when (action) {
                    TransferAction.Pause -> model.pauseTransfer(record.id)
                    TransferAction.Resume, TransferAction.Retry -> model.resumeTransfer(record.id)
                    TransferAction.Cancel -> model.cancelTransfer(record.id)
                    TransferAction.Prioritize -> model.prioritizeTransfer(record.id)
                }
            }
            if (record.allows(TransferAction.Pause)) add(Choice(appString(R.string.ui_pause_download), Symbol.Pause) {
                control(TransferAction.Pause)
            })
            if (record.allows(TransferAction.Resume)) add(Choice(appString(if (tab == TaskTab.Upload) R.string.upload_resume else R.string.ui_resume_download), Symbol.Play) {
                control(TransferAction.Resume)
            })
            if (record.allows(TransferAction.Retry)) add(Choice(appString(R.string.ui_retry_download), Symbol.Refresh) {
                control(TransferAction.Retry)
            })
            if (record.allows(TransferAction.Prioritize) && model.localTransfers.any { it.id != id && it.allows(TransferAction.Prioritize) }) {
                add(Choice(appString(R.string.transfer_prioritize), Symbol.Clock) { control(TransferAction.Prioritize) })
            }
            if (key != null && record.pauseReason == TransferPauseReason.AccessLost && record.destination != null) {
                add(Choice(appString(R.string.transfer_select_original_folder), Symbol.Folder) {
                    actions.chooseTransferAccess(key)
                })
            }
            if (record.allows(TransferAction.Cancel)) {
                add(Choice(if (tab == TaskTab.Upload) appString(R.string.ui_cancel_upload) else appString(R.string.ui_cancel_download), Symbol.Trash,
                    appString(R.string.ui_completed_files_kept), dangerous = true) { control(TransferAction.Cancel) })
            }
            add(Choice(appString(R.string.ui_view_details), Symbol.Info, action = details))
        }, allowWhileBusy = true)
    }

    private inner class Pages : RecyclerView.Adapter<TaskPage>() {
        override fun getItemCount() = TaskTab.entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TaskPage {
            val refresh = SwipeRefreshLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            }
            val list = RecyclerView(parent.context).apply {
                layoutManager = LinearLayoutManager(context)
                itemAnimator = null
                clipToPadding = false
                setPadding(0, 0, 0, context.dp(8))
            }
            refresh.addView(list, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            return TaskPage(refresh, list)
        }

        override fun onBindViewHolder(page: TaskPage, position: Int) {
            page.list.adapter = rowAdapters[position]
            val cloud = position == TaskTab.Cloud.ordinal
            page.refresh.isEnabled = cloud
            page.refresh.setOnRefreshListener(if (cloud) SwipeRefreshLayout.OnRefreshListener(actions::refresh) else null)
            page.refresh.isRefreshing = cloud && cloudRefreshing
            if (cloud) cloudRefresh = page.refresh
        }

        override fun onViewRecycled(page: TaskPage) {
            if (cloudRefresh === page.refresh) cloudRefresh = null
            page.list.adapter = null
        }
    }

    private class TaskPage(val refresh: SwipeRefreshLayout, val list: RecyclerView) : RecyclerView.ViewHolder(refresh)
}

internal fun cloudTaskPreview(task: JSONObject): PreviewFile? {
    val file = task.optJSONObject("reference_resource")
    val thumbnail = httpsUri(file?.stringOrNull("thumbnail_link"))
        ?: httpsUri(task.stringOrNull("thumbnail_link")) ?: return null
    val id = file?.stringOrNull("id") ?: task.stringOrNull("file_id")
        ?: task.stringOrNull("id")?.let { "offline-task:$it" } ?: return null
    return PreviewFile(CloudFile(
        id = id,
        name = file?.stringOrNull("name") ?: task.optString("name"),
        folder = false,
        bytes = task.optLong("file_size"),
        modified = file?.stringOrNull("modified_time").orEmpty(),
        thumbnail = thumbnail,
        created = file?.stringOrNull("created_time").orEmpty(),
    ), canRefreshLink = false)
}
