package com.snaix.pikpak

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.player.MiniPlayerHostActivity
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.WorkspaceLocation
import com.snaix.pikpak.workspace.WorkspaceView
import java.util.UUID
import kotlinx.coroutines.launch

/** One request per window, shared across recreation. Only the opaque id goes into the Intent. */
internal class LibraryWindow private constructor(
    val model: CloudModel,
    val route: WorkspaceLocation,
    val access: PlaybackAccess,
) {
    private val id = UUID.randomUUID().toString()

    fun isCurrent() = windows[id] === this && model.location === route && model.playbackAccess() == access

    fun containsCurrentRoute() = windows[id] === this && model.playbackAccess() == access &&
        generateSequence(model.location) { it.parent }.any { it === route }

    fun release() {
        val pop = isCurrent()
        windows.remove(id)
        if (pop) model.closeLibraryWindow(route)
    }

    companion object {
        private const val REQUEST = "library_window"
        private val windows = mutableMapOf<String, LibraryWindow>()

        fun from(intent: Intent) = windows[intent.getStringExtra(REQUEST)]

        fun hasDetail() = windows.values.any { it.route.libraryFileId != null && it.isCurrent() }

        fun open(activity: AppCompatActivity, model: CloudModel, route: WorkspaceLocation) {
            val access = model.playbackAccess() ?: return
            if (windows.values.any { it.model === model && it.route === route && it.access == access }) return
            val launch = LibraryWindow(model, route, access)
            windows[launch.id] = launch
            val type = if (route.libraryFileId != null) LibraryDetailActivity::class.java else LibraryBrowseActivity::class.java
            try {
                activity.startActivity(Intent(activity, type).putExtra(REQUEST, launch.id))
            } catch (_: RuntimeException) {
                launch.release()
                model.notice = activity.getString(R.string.library_unavailable)
            }
        }
    }
}

/** Keep the complete parent (including its toolbar and scroll position) in the Android back stack. */
class LibraryBrowseActivity : MiniPlayerHostActivity() {
    private var request: LibraryWindow? = null
    private var workspace: WorkspaceView? = null
    private var actions: CloudActions? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launch = LibraryWindow.from(intent)
        request = launch
        if (launch == null || !launch.containsCurrentRoute()) {
            finish()
            return
        }
        afterAppUnlock {
            val controls = CloudActions(this, launch.model)
            actions = controls
            val view = WorkspaceView(this, launch.model, controls, launch)
            workspace = view
            setContentView(view.host)
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    launch.model.observe { launch.model.notice.takeIf { launch.isCurrent() } }.collect { message ->
                        if (message != null && launch.isCurrent() && !appLocked) {
                            controls.showNotice(message)
                            launch.model.notice = null
                        }
                    }
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        workspace?.openLibraryChildIfNeeded()
    }

    override fun onAppLocked() {
        super.onAppLocked()
        actions?.dismissDialogs()
    }

    override fun onPause() {
        if (isFinishing) request?.release()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) request?.release()
        workspace?.dispose()
        actions?.dismissDialogs()
        super.onDestroy()
    }
}
