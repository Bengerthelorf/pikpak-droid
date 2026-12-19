package com.snaix.pikpak.update

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.snaix.pikpak.CoreRuntime
import com.snaix.pikpak.CoreVersion
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.R
import com.snaix.pikpak.settings.appString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface InstallState {
    data object Idle : InstallState
    data object Checking : InstallState
    data class Available(val release: CoreRelease) : InstallState
    data class Downloading(val release: CoreRelease, val percent: Int) : InstallState
    data class Probe(val release: CoreRelease) : InstallState
    data object Verifying : InstallState
    data class Message(val text: String) : InstallState
    data object Installed : InstallState
}

/** First launch and in-app updates use the same download and independent JNI probe. */
internal class CoreInstall(app: Application) : AndroidViewModel(app) {
    val state = MutableStateFlow<InstallState>(InstallState.Idle)
    private val context get() = getApplication<DroidApplication>()

    private fun run(block: suspend () -> InstallState) {
        viewModelScope.launch {
            state.value = try {
                withContext(Dispatchers.IO) { block() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                InstallState.Message(error.message ?: appString(R.string.ui_update_failed))
            }
        }
    }

    fun check() {
        state.value = InstallState.Checking
        run {
            require(android.os.Process.is64Bit() && "arm64-v8a" in android.os.Build.SUPPORTED_64_BIT_ABIS) {
                appString(R.string.model_core_choose_arm)
            }
            val release = CoreReleases.latest()
            val selected = CoreRuntime.pending(context)
            when {
                CoreRuntime.active == null -> download(release)
                selected != null && !CoreReleases.newer(release.version, selected.version) ->
                    InstallState.Message(appString(R.string.ui_core_is_current))
                else -> InstallState.Available(release)
            }
        }
    }

    fun install(release: CoreRelease) {
        state.value = InstallState.Downloading(release, 0)
        run { download(release) }
    }

    private fun download(release: CoreRelease): InstallState {
        state.value = InstallState.Downloading(release, 0)
        CoreRuntime.download(context, release) { bytes ->
            val percent = (100 * bytes / release.size).toInt()
            if ((state.value as? InstallState.Downloading)?.percent != percent)
                state.value = InstallState.Downloading(release, percent)
        }
        return InstallState.Probe(release)
    }

    fun verified(version: CoreVersion) {
        state.value = InstallState.Verifying
        run {
            // A probe result may outlive this process. Finish verifying the previous selection first.
            context.awaitCore()
            CoreRuntime.select(context, version)
            if (CoreRuntime.active == null) {
                CoreRuntime.start(context)
                check(CoreRuntime.active == version) { appString(R.string.model_core_probe_failed) }
                withContext(Dispatchers.Main) { context.activeCloudModel?.restoreSession() }
                InstallState.Installed
            } else InstallState.Message(appString(R.string.ui_core_verified))
        }
    }
}
