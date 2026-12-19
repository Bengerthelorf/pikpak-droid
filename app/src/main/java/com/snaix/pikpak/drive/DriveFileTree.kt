package com.snaix.pikpak.drive

import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.settings.appearanceTheme
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.drive.tree.DriveMindMapItem
import com.snaix.pikpak.drive.tree.DriveMindMapView
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import java.text.Collator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal enum class DriveTreeStatus(val label: Int) {
    Loading(R.string.drive_file_tree_loading),
    Unavailable(R.string.drive_file_tree_uncached),
    Empty(R.string.ui_empty_folder),
}

internal data class DriveTreeRow(
    val parent: String?,
    val file: CloudFile?,
    val expanded: Boolean = false,
    val status: DriveTreeStatus? = null,
)

/** Each directory holds a complete child listing. Expanded branches alone enter the layout. */
internal class DriveFileTree(private val root: Folder, private val byName: Comparator<CloudFile>) {
    private val directories = mutableMapOf<String, List<CloudFile>?>()
    private val expanded = mutableSetOf(root.id)

    fun setChildren(parent: String, children: List<CloudFile>?) {
        directories[parent] = children?.sortedWith(compareByDescending(CloudFile::folder).then(byName))
    }

    fun toggle(folder: String): Boolean = if (expanded.remove(folder)) false else expanded.add(folder)

    fun needsRead(folder: String) = directories[folder] == null

    fun rows(): List<DriveTreeRow> = buildList {
        val pending = ArrayDeque<DriveTreeRow>()
        val seen = mutableSetOf<String>()
        pending.addLast(DriveTreeRow(null, CloudFile(root.id, root.name, folder = true), root.id in expanded))
        while (pending.isNotEmpty()) {
            val row = pending.removeLast()
            val file = row.file
            if (file != null && (row.parent != null && file.id.isBlank() || !seen.add(file.id))) continue
            add(row)
            if (file == null || !row.expanded) continue
            val children = directories[file.id]
            if (children.isNullOrEmpty()) {
                val status = when {
                    file.id !in directories -> DriveTreeStatus.Loading
                    children == null -> DriveTreeStatus.Unavailable
                    else -> DriveTreeStatus.Empty
                }
                pending.addLast(DriveTreeRow(file.id, null, status = status))
            } else {
                for (child in children.asReversed()) {
                    pending.addLast(DriveTreeRow(file.id, child, child.folder && child.id in expanded))
                }
            }
        }
    }
}

internal fun showDriveTree(activity: AppCompatActivity, model: CloudModel, actions: CloudActions) {
    val access = model.playbackAccess() ?: return
    val origin = model.location
    val privacy = activity.appPrivacy
    val epoch = privacy?.accessEpoch
    fun current() = model.location === origin && model.playbackAccess() == access &&
        privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
    if (!current()) return

    val root = model.folder
    val context = activity
    val collator = Collator.getInstance(context.resources.configuration.locales[0])
    val tree = DriveFileTree(root) { a, b -> collator.compare(a.name, b.name) }
    val dialog = AppCompatDialog(activity, activity.appearanceTheme())
    dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
    val canvas = DriveMindMapView(context)
    val surface = context.themeColor(android.R.attr.colorBackground, 0xfff7f7fa.toInt())
    val ink = context.contentTextColors()?.defaultColor ?: 0xff202124.toInt()
    val toolbar = Toolbar(context).apply {
        setTitle(R.string.drive_file_tree_title)
        subtitle = (model.currentFolderRoute() ?: FolderRoute(emptyList())).details(context.getString(R.string.ui_cloud_drive))
        navigationIcon = context.icon(Symbol.Back, ink)?.apply { isAutoMirrored = true }
        setNavigationContentDescription(R.string.workspace_settings_back)
        setNavigationOnClickListener { dialog.dismiss() }
        menu.add(R.string.drive_file_tree_reset).apply {
            icon = context.icon(Symbol.Folder, ink)
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { canvas.recenter(); true }
        }
    }
    val body = FrameLayout(context).apply {
        addView(canvas, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val controls = context.row().apply {
            addView(context.button("−") { canvas.zoomBy(0.8f) }.apply {
                contentDescription = context.getString(R.string.drive_file_tree_zoom_out)
                minWidth = context.controlTouchSize
                minimumWidth = context.controlTouchSize
            })
            addView(context.button("+") { canvas.zoomBy(1.25f) }.apply {
                contentDescription = context.getString(R.string.drive_file_tree_zoom_in)
                minWidth = context.controlTouchSize
                minimumWidth = context.controlTouchSize
            })
        }
        addView(controls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END,
        ).apply {
            marginEnd = context.dp(12)
            bottomMargin = context.dp(12)
        })
    }
    val content = context.column().apply {
        setBackgroundColor(surface)
        addFullWidth(toolbar)
        addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }
    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.updatePadding(left = safe.left, top = safe.top, right = safe.right, bottom = safe.bottom)
        WindowInsetsCompat.CONSUMED
    }
    dialog.setContentView(content)

    // Stable keys let accessibility and the camera keep their target while a branch is redrawn.
    val keys = mutableMapOf<Pair<String?, String?>, Int>()
    var rowsByKey = emptyMap<Int, DriveTreeRow>()
    var folders = emptyMap<String, DriveTreeRow>()
    val loads = mutableMapOf<String, Job>()

    fun render(focus: Int? = null) {
        val visible = tree.rows()
        folders = visible.mapNotNull { row -> row.file?.takeIf(CloudFile::folder)?.let { it.id to row } }.toMap()
        fun key(row: DriveTreeRow) = keys.getOrPut(row.parent to row.file?.id) { keys.size + 1 }
        rowsByKey = visible.associateBy(::key)
        val folderKeys = folders.mapValues { key(it.value) }
        canvas.display(visible.map { row ->
            val file = row.file
            DriveMindMapItem(
                key(row),
                row.parent?.let(folderKeys::get),
                file?.name ?: context.getString(checkNotNull(row.status).label),
                file?.typeSymbol,
                file?.folder == true,
                row.expanded,
            )
        }, focus)
    }

    fun read(parent: String, focus: Int? = null, replace: Boolean = false) {
        if (!replace && loads[parent]?.isActive == true) return
        loads[parent]?.cancel()
        loads[parent] = activity.lifecycleScope.launch {
            val files = try {
                model.readCachedFileTreeFolder(access, parent)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (!current()) dialog.dismiss()
            else {
                tree.setChildren(parent, files)
                render(focus)
            }
        }
    }

    canvas.openItem = { key ->
        val row = rowsByKey[key]
        val file = row?.file
        if (current() && file != null && row.parent != null) {
            val path = generateSequence(row.parent) { folders[it]?.parent }
                .takeWhile { it != root.id }
                .mapNotNull { folders[it]?.file?.let { folder -> Folder(folder.id, folder.name) } }
                .toList().asReversed()
            dialog.dismiss()
            model.revealDriveTreeItem(origin, path, file.id)
        } else if (file != null || !current()) {
            dialog.dismiss()
        }
    }
    canvas.toggleFolder = { key ->
        val folder = rowsByKey[key]?.file?.takeIf(CloudFile::folder)
        if (!current()) dialog.dismiss()
        else if (folder != null) {
            val opened = tree.toggle(folder.id)
            render(key)
            if (opened && tree.needsRead(folder.id)) read(folder.id, focus = key)
        }
    }
    val refresh = activity.lifecycleScope.launch {
        model.observe { model.loading }.drop(1).collect { loading ->
            if (!current()) dialog.dismiss()
            else if (!loading) read(root.id, replace = true)
        }
    }
    dialog.setOnDismissListener {
        refresh.cancel()
        loads.values.forEach(Job::cancel)
    }
    actions.show(dialog)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(surface))
        setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.setDecorFitsSystemWindows(this, false)
        WindowCompat.getInsetsController(this, content).apply {
            val light = androidx.core.graphics.ColorUtils.calculateLuminance(surface) > 0.5
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        ViewCompat.requestApplyInsets(content)
    }
    render()
    read(root.id)
}
