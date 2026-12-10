package com.snaix.pikpak.update

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.snaix.pikpak.DroidUpdateApk
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.ui.dp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface UpdateDownloadState {
    data object Waiting : UpdateDownloadState
    data class Downloading(val percent: Int) : UpdateDownloadState
    data class Ready(val apk: File) : UpdateDownloadState
    data object Failed : UpdateDownloadState
}

internal class DroidUpdateDownloadModel : ViewModel() {
    private val current = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Waiting)
    internal val state = current.asStateFlow()
    private var pendingInstall = false

    fun start(app: Context, release: DroidRelease, openInstaller: Boolean = true) {
        if (current.value is UpdateDownloadState.Downloading) return
        current.value = UpdateDownloadState.Downloading(0)
        viewModelScope.launch {
            try {
                val apk = DroidUpdateApk.download(app, release) { current.value = UpdateDownloadState.Downloading(it) }
                pendingInstall = openInstaller
                current.value = UpdateDownloadState.Ready(apk)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                current.value = UpdateDownloadState.Failed
            }
        }
    }

    fun consumeInstallRequest(): Boolean = pendingInstall.also { pendingInstall = false }
}

class DroidUpdateDialog : DialogFragment() {
    private val download by lazy { ViewModelProvider(this)[DroidUpdateDownloadModel::class.java] }
    private val release by lazy {
        val data = requireArguments()
        DroidRelease(requireNotNull(data.getString("tag")), data.getLong("bytes"), data.getString("digest"))
    }
    private lateinit var progress: SeslProgressBar
    private var messageOverride: Int? = null

    private val allowInstall = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val ready = download.state.value as? UpdateDownloadState.Ready ?: return@registerForActivityResult
        if (requireContext().packageManager.canRequestPackageInstalls()) requestInstall(ready.apk)
        else showInstallMessage(R.string.app_update_allow_install)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("restore_download") == true && download.state.value == UpdateDownloadState.Waiting) {
            download.start(requireContext().applicationContext, release, openInstaller = false)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                download.state.collect { state ->
                    render(state)
                    if (state is UpdateDownloadState.Ready && !requireActivity().isInPictureInPictureMode &&
                        download.consumeInstallRequest()
                    ) requestInstall(state.apk)
                }
            }
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val builder = AlertDialog.Builder(requireContext())
        val themedContext = builder.context
        progress = SeslProgressBar(themedContext, null, 0, androidx.appcompat.R.style.Widget_AppCompat_ProgressBar_Horizontal)
        return builder.setTitle(getString(R.string.app_update_available, release.version))
            .setMessage(getString(R.string.app_update_download_description, readableBytes(release.apkSize)))
            .setView(FrameLayout(themedContext).apply {
                setPaddingRelative(themedContext.dp(24), 0, themedContext.dp(24), themedContext.dp(8))
                addView(progress, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            })
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.app_update_download, null)
            .create()
    }

    override fun onStart() {
        super.onStart()
        (requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            when (val state = download.state.value) {
                is UpdateDownloadState.Ready -> requestInstall(state.apk)
                is UpdateDownloadState.Downloading -> Unit
                else -> download.start(requireContext().applicationContext, release)
            }
        }
        render(download.state.value)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = download.state.value
        outState.putBoolean("restore_download", state is UpdateDownloadState.Downloading || state is UpdateDownloadState.Ready)
    }

    private fun render(state: UpdateDownloadState) {
        val alert = dialog as? AlertDialog ?: return
        val message = when (state) {
            UpdateDownloadState.Waiting -> getString(R.string.app_update_download_description, readableBytes(release.apkSize))
            is UpdateDownloadState.Downloading -> getString(R.string.app_update_downloading, state.percent)
            is UpdateDownloadState.Ready -> getString(messageOverride ?: R.string.app_update_ready)
            UpdateDownloadState.Failed -> getString(R.string.app_update_download_failed)
        }
        progress.visibility = if (state is UpdateDownloadState.Downloading) View.VISIBLE else View.GONE
        if (state is UpdateDownloadState.Downloading) progress.progress = state.percent
        alert.setMessage(message)
        alert.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            isEnabled = state !is UpdateDownloadState.Downloading
            setText(when (state) {
                is UpdateDownloadState.Ready -> R.string.app_update_install
                UpdateDownloadState.Failed -> R.string.ui_retry
                else -> R.string.app_update_download
            })
        }
    }

    private fun requestInstall(apk: File) {
        val context = requireContext()
        try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                showInstallMessage(R.string.app_update_allow_install)
                allowInstall.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null)))
            } else {
                messageOverride = null
                startActivity(DroidUpdateApk.installIntent(context, apk))
            }
        } catch (_: Exception) {
            if (apk.isFile) showInstallMessage(R.string.app_update_install_failed)
            else download.start(context.applicationContext, release)
        }
    }

    private fun showInstallMessage(message: Int) {
        messageOverride = message
        render(download.state.value)
    }

    companion object {
        internal const val TAG = "droid_update"

        internal fun forRelease(release: DroidRelease) = DroidUpdateDialog().apply {
            arguments = bundleOf("tag" to release.tag, "bytes" to release.apkSize, "digest" to release.apkSha256)
        }
    }
}
