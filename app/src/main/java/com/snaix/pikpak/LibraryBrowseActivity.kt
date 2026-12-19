package com.snaix.pikpak

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.snaix.pikpak.ui.LoadingIndicator
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.workspace.LibraryRouteState
import kotlinx.coroutines.launch
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.player.MiniPlayerHostActivity
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.WorkspaceLocation
import com.snaix.pikpak.workspace.WorkspaceView
import java.util.UUID

/** One request per window, shared across recreation. Only the opaque id goes into the Intent. */
internal class LibraryWindow private constructor(
    val model: CloudModel,
    val route: WorkspaceLocation,
    val access: PlaybackAccess,
    private val id: String = UUID.randomUUID().toString(),
) {
    fun save(state: Bundle) {
        val selection = access.stamp?.restoreId ?: return
        if (!containsCurrentRoute()) return
        state.putString(REQUEST, id)
        state.putString(ROUTE, LibraryRouteState.capture(model, route, selection).encode())
        state.putString(PROCESS, processId)
    }

    fun isCurrent() = windows[id] === this && model.location === route && model.playbackAccess() == access

    fun containsCurrentRoute() = windows[id] === this && model.playbackAccess() == access &&
        generateSequence(model.location) { it.parent }.any { it === route }

    fun release() {
        val pop = isCurrent()
        if (windows[id] === this) windows.remove(id)
        if (pop) model.closeLibraryWindow(route)
    }

    companion object {
        private const val REQUEST = "library_window"
        private const val ROUTE = "library_route"
        private const val PROCESS = "library_process"
        private val processId = UUID.randomUUID().toString()
        private val windows = mutableMapOf<String, LibraryWindow>()

        // Another configuration change may arrive before unlock or session restoration finishes.
        @Suppress("DEPRECATION")
        fun pendingState(state: Bundle?): Bundle? {
            if (state?.getString(REQUEST) == null) return null
            return Bundle().apply {
                putString(REQUEST, state.getString(REQUEST))
                putString(PROCESS, state.getString(PROCESS))
                putString(ROUTE, state.getString(ROUTE))
                putBundle("libraryScroll", state.getBundle("libraryScroll"))
                putParcelable("detailScroll", state.getParcelable<android.os.Parcelable>("detailScroll"))
            }
        }

        fun attach(host: MiniPlayerHostActivity, state: Bundle?, detail: Boolean, ready: (LibraryWindow) -> Unit) {
            val id = host.intent.getStringExtra(REQUEST)
            val active = windows[id]
            if (active != null) {
                if (!active.containsCurrentRoute() || (active.route.libraryFileId != null) != detail) {
                    active.release()
                    host.finish()
                } else {
                    val pending = object : DefaultLifecycleObserver {
                        override fun onDestroy(owner: LifecycleOwner) {
                            if (host.isFinishing) active.release()
                        }
                    }
                    host.lifecycle.addObserver(pending)
                    host.afterAppUnlock {
                        if (active.containsCurrentRoute() && !host.isFinishing && !host.isDestroyed) {
                            host.lifecycle.removeObserver(pending)
                            ready(active)
                        } else host.finish()
                    }
                }
                return
            }
            if (id == null || state == null || state.getString(REQUEST) != id || state.getString(PROCESS) == processId ||
                !state.containsKey(ROUTE)) {
                host.finish()
                return
            }
            host.setContentView(android.widget.FrameLayout(host).apply {
                addView(LoadingIndicator(context).apply { contentDescription = host.getString(R.string.library_loading) },
                    android.widget.FrameLayout.LayoutParams(host.dp(40), host.dp(40), android.view.Gravity.CENTER))
            })
            host.afterAppUnlock {
                host.lifecycleScope.launch {
                    val model = (host.application as DroidApplication).cloudModel
                    val session = model.awaitSession()
                    host.lifecycle.withResumed {
                        host.afterAppUnlock attach@ {
                            if (host.isFinishing || host.isDestroyed) return@attach
                            val access = model.playbackAccess()
                            val saved = session?.let { LibraryRouteState.decode(state.getString(ROUTE), it.restoreId, detail) }
                            val route = if (saved != null && access?.stamp == session) model.restoreLibraryWindow(saved) else null
                            if (route == null || access == null || !model.isCurrentAccount(session)) {
                                model.notice = host.getString(R.string.library_unavailable)
                                host.finish()
                            } else {
                                val window = LibraryWindow(model, route, access, id)
                                windows[id] = window
                                ready(window)
                            }
                        }
                    }
                }
            }
        }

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
    private var restoring: Bundle? = null
    private var workspace: WorkspaceView? = null
    private var actions: CloudActions? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoring = LibraryWindow.pendingState(savedInstanceState)
        LibraryWindow.attach(this, restoring, detail = false) { launch ->
            restoring = null
            request = launch
            val controls = CloudActions(this, launch.model)
            actions = controls
            val view = WorkspaceView(this, launch.model, controls, launch, savedInstanceState)
            workspace = view
            setContentView(view.host)
            controls.observeNotices(launch::isCurrent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        restoring?.let(outState::putAll)
        request?.save(outState)
        workspace?.saveLibraryScroll(outState)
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
