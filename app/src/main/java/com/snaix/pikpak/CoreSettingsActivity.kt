package com.snaix.pikpak

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.repeatOnLifecycle
import com.snaix.pikpak.update.CoreInstall
import com.snaix.pikpak.update.InstallState
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.player.MiniPlayerHostActivity
import com.snaix.pikpak.ui.showBackButton
import dev.oneuiproject.oneui.layout.ToolbarLayout
import kotlinx.coroutines.launch

class CoreSettingsActivity : MiniPlayerHostActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.workspace_settings)
        findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).apply {
            setTitle("PikPak Core")
            showBackButton(::finish)
        }
        if (savedInstanceState == null) supportFragmentManager.beginTransaction()
            .replace(R.id.workspace_settings_preferences, CorePreferences()).commitNow()
    }
}

class CorePreferences : PreferenceFragmentCompat() {
    private val install by lazy { ViewModelProvider(this)[CoreInstall::class.java] }
    private lateinit var current: Preference
    private lateinit var checkUpdates: Preference
    private lateinit var restore: Preference
    private lateinit var close: Preference
    private var expectedVersion: String? = null
    private var expectedHash: String? = null
    private var confirmation: AlertDialog? = null

    private val probe = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val version = data?.getStringExtra("version")
        val revision = data?.getStringExtra("revision")
        val hash = data?.getStringExtra("sha")
        if (result.resultCode == Activity.RESULT_OK && version != null && revision != null && hash != null &&
            hash == expectedHash && version == expectedVersion) {
            install.verified(CoreVersion(version, revision, hash))
        } else {
            install.state.value = InstallState.Message(getString(R.string.model_core_probe_failed))
        }
        expectedVersion = null
        expectedHash = null
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val context = requireContext()
        expectedVersion = savedInstanceState?.getString("version")
        expectedHash = savedInstanceState?.getString("sha")
        preferenceScreen = preferenceManager.createPreferenceScreen(context)
        fun row(label: String, action: (() -> Unit)? = null) = Preference(context).apply {
            title = label
            isIconSpaceReserved = false
            isSelectable = action != null
            if (action != null) setOnPreferenceClickListener { action(); true }
            preferenceScreen.addPreference(this)
        }
        current = row("")
        checkUpdates = row(getString(R.string.ui_check_core_updates), install::check)
        restore = row("") {
            val target = if (CoreRuntime.pending(context) != CoreRuntime.active) CoreRuntime.active
                else CoreRuntime.previous(context)
            target?.let { CoreRuntime.select(context, it) }
            install.state.value = InstallState.Idle
            render(InstallState.Idle)
        }
        close = row(getString(R.string.ui_close_to_switch_core)) {
            AlertDialog.Builder(context).setTitle(getString(R.string.ui_close_app_title))
                .setMessage(getString(R.string.ui_close_app_core_description))
                .setNegativeButton(getString(R.string.ui_cancel), null)
                .setPositiveButton(getString(R.string.ui_close_app)) { _, _ ->
                    requireActivity().finishAndRemoveTask()
                    Process.killProcess(Process.myPid())
                }.show()
        }
        preferenceScreen.applySummaryColors()
        if (expectedHash != null) install.state.value = InstallState.Verifying
        if (!CoreRuntime.restartRequired && CoreRuntime.active == null && install.state.value == InstallState.Idle) install.check()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { install.state.collect(::render) }
        }
    }

    private fun render(state: InstallState) {
        val context = requireContext()
        val active = CoreRuntime.active
        val selected = CoreRuntime.pending(context)
        val switching = active != null && selected != null && selected != active
        val fallback = if (switching) active else CoreRuntime.previous(context)?.takeIf { it != active }
        current.title = getString(if (active == null) R.string.core_setup_needed else R.string.ui_core_in_use)
        current.summary = listOfNotNull(
            active?.description ?: getString(R.string.core_setup_description),
            CoreRuntime.recovery,
            if (switching) getString(R.string.ui_core_next_start, selected.description) else null
        ).joinToString("\n")
        checkUpdates.title = when (state) {
            InstallState.Checking -> getString(R.string.core_checking)
            is InstallState.Downloading -> getString(R.string.core_downloading, state.version, state.percent)
            InstallState.Verifying, is InstallState.Probe -> getString(R.string.core_verifying)
            else -> getString(if (active == null) R.string.ui_retry else R.string.ui_check_core_updates)
        }
        checkUpdates.summary = (state as? InstallState.Message)?.text ?: getString(R.string.ui_core_updates_description)
        checkUpdates.isEnabled = state == InstallState.Idle || state is InstallState.Message
        restore.isVisible = active != null && fallback != null && checkUpdates.isEnabled
        restore.title = getString(R.string.core_restore_version, fallback?.version.orEmpty())
        close.isVisible = switching && checkUpdates.isEnabled
        if (CoreRuntime.restartRequired) {
            checkUpdates.isVisible = false
            close.isVisible = true
            return
        }
        when (state) {
            is InstallState.Available -> if (confirmation == null) {
                val release = state.release
                confirmation = AlertDialog.Builder(context)
                    .setTitle(getString(R.string.ui_update_core_title, release.version))
                    .setMessage(getString(R.string.ui_update_core_body, readableBytes(release.size)))
                    .setNegativeButton(R.string.ui_cancel, null)
                    .setPositiveButton(R.string.ui_download_and_verify) { _, _ -> install.install(release) }
                    .setOnDismissListener {
                        confirmation = null
                        install.state.compareAndSet(state, InstallState.Idle)
                    }.show()
            }
            is InstallState.Probe -> {
                expectedVersion = state.release.version
                expectedHash = state.release.sha256
                install.state.value = InstallState.Verifying
                probe.launch(Intent(context, CoreProbeActivity::class.java).putExtra("sha", expectedHash))
            }
            InstallState.Installed -> {
                requireActivity().setResult(Activity.RESULT_OK)
                requireActivity().finish()
            }
            else -> Unit
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("version", expectedVersion)
        outState.putString("sha", expectedHash)
    }

    override fun onDestroyView() {
        confirmation?.setOnDismissListener(null)
        confirmation?.dismiss()
        confirmation = null
        super.onDestroyView()
    }
}
