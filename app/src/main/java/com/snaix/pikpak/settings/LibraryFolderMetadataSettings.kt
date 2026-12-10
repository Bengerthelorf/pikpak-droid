package com.snaix.pikpak.settings

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.*
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.library.LibrarySource
import com.snaix.pikpak.library.metadata.LibraryMetadataPolicy
import com.snaix.pikpak.library.metatube.MetaTubeConfigStore
import com.snaix.pikpak.library.theporndb.ThePornDbConfigStore
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.accentColor
import com.snaix.pikpak.ui.icon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class LibraryFolderMetadataSettingsFragment : PreferenceFragmentCompat() {
    private data class Scope(val starting: Boolean, val access: PlaybackAccess?, val locked: Boolean, val epoch: Long)

    private val host get() = requireActivity() as SettingsActivity
    private val app get() = host.application as DroidApplication
    private val model get() = app.cloudModel
    private val refresh = MutableStateFlow(0L)
    private var displayedScope: Scope? = null
    private var sourceSheet: LibraryMetadataSourceSheet? = null
    private var saving = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        showStatus(R.string.library_metadata_folders_loading)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(model.observe { model.starting to model.playbackAccess() }, app.appPrivacy.state, refresh) {
                        (starting, access), privacy, _ ->
                    Scope(starting, access, privacy.locked, app.appPrivacy.accessEpoch)
                }.collectLatest(::loadSources)
            }
        }
    }

    override fun onStop() {
        dismissSourceSheet()
        super.onStop()
    }

    private suspend fun loadSources(scope: Scope) {
        if (displayedScope != scope) {
            displayedScope = scope
            dismissSourceSheet()
            host.showLibraryFolderTitle(null)
            showStatus(R.string.library_metadata_folders_loading)
        }
        val access = scope.access
        val unavailable = when {
            scope.locked -> R.string.library_metadata_folders_locked
            scope.starting -> R.string.library_metadata_folders_loading
            access == null -> R.string.library_metadata_folders_account
            else -> null
        }
        if (unavailable != null) {
            showStatus(unavailable)
            return
        }
        if (access == null || !current(scope)) return
        val sources = try {
            model.librarySourcesForMetadataSettings(access)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (current(scope)) showStatus(R.string.library_metadata_folders_unavailable, retry = true)
            return
        }
        if (!current(scope)) return
        if (arguments?.getBoolean(FOLDER_DETAIL) == true) {
            val id = arguments?.getString(FOLDER_ID)
            val selected = sources.firstOrNull { arguments?.getString(FOLDER_OWNER) == access.owner && it.folder.id == id }
            if (selected == null) {
                host.showLibraryFolderTitle(null)
                showStatus(R.string.library_metadata_folder_unavailable)
            } else renderFolder(scope, selected)
        } else if (sources.isEmpty()) {
            showStatus(R.string.library_metadata_folders_empty)
        } else renderSources(scope, access, sources)
    }

    private fun current(scope: Scope): Boolean = isAdded && !app.appPrivacy.state.value.locked &&
        scope.epoch == app.appPrivacy.accessEpoch && scope.access == model.playbackAccess() && !model.starting

    private fun renderSources(scope: Scope, access: PlaybackAccess, sources: List<LibrarySource>) = render {
        sources.forEach { source ->
            addPreference(Preference(context).apply {
                title = source.folder.name
                setSummary(if (source.metadata.automatic) R.string.library_metadata_automatic_on
                    else R.string.library_metadata_automatic_off)
                icon = context.icon(Symbol.Folder, context.accentColor())
                isPersistent = false
                setOnPreferenceClickListener {
                    if (current(scope)) startActivity(libraryMetadataFolderIntent(context, access, source.folder.id))
                    true
                }
            })
        }
    }

    private fun renderFolder(scope: Scope, source: LibrarySource) {
        host.showLibraryFolderTitle(source.folder.name)
        render {
            addPreference(SwitchPreferenceCompat(context).apply {
                key = AUTOMATIC
                setTitle(R.string.library_metadata_automatic)
                setSummary(R.string.library_metadata_automatic_summary)
                isPersistent = false
                isIconSpaceReserved = false
                isEnabled = !saving
                isChecked = source.metadata.automatic
                setOnPreferenceChangeListener { _, value ->
                    save(scope, source, source.metadata.copy(automatic = value == true))
                    false
                }
            })
            category(R.string.metadata_settings).apply {
                if (source.metadata.effectiveSourceIds.isNotEmpty()) {
                    addPreference(LibraryMetadataSourceRows(context, source.metadata.effectiveSourceIds) { ids ->
                        saveSources(scope, source, ids)
                    }.apply {
                        key = SOURCES
                        isEnabled = !saving
                    })
                }
                addPreference(Preference(context).apply {
                    key = ADD_SOURCES
                    setTitle(R.string.library_metadata_add_sources)
                    icon = context.icon(Symbol.Plus, context.accentColor())
                    isPersistent = false
                    isEnabled = !saving
                    setOnPreferenceClickListener { pickSources(scope, source); true }
                })
            }
        }
    }

    private fun pickSources(scope: Scope, source: LibrarySource) {
        val manager = parentFragmentManager
        if (!current(scope) || saving || manager.isStateSaved) return
        val tag = "library-metadata-source-picker"
        if (manager.findFragmentByTag(tag) != null) return
        val context = requireContext()
        sourceSheet = LibraryMetadataSourceSheet().apply {
            selected = source.metadata.effectiveSourceIds
            notes = if (adultMetadataEnabled(context)) {
                listOfNotNull(
                    R.string.library_metadata_metatube_not_configured.takeUnless { MetaTubeConfigStore(context).configured },
                    R.string.library_metadata_theporndb_not_configured.takeUnless { ThePornDbConfigStore(context).configured },
                )
            } else {
                listOf(R.string.library_metadata_adult_disabled)
            }
            applyChanges = { ids -> saveSources(scope, source, ids) }
            showNow(manager, tag)
        }
    }

    private fun dismissSourceSheet() {
        sourceSheet?.dismissAllowingStateLoss()
        sourceSheet = null
    }

    private fun saveSources(scope: Scope, source: LibrarySource, ids: List<String>) {
        if (ids != source.metadata.effectiveSourceIds) save(scope, source, source.metadata.copy(sourceIds = ids))
    }

    private fun save(scope: Scope, source: LibrarySource, policy: LibraryMetadataPolicy) {
        val access = scope.access ?: return
        if (saving || !current(scope) || policy == source.metadata) return
        saving = true
        findPreference<Preference>(AUTOMATIC)?.isEnabled = false
        findPreference<Preference>(SOURCES)?.isEnabled = false
        findPreference<Preference>(ADD_SOURCES)?.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val saved = model.updateLibraryMetadataPolicy(access, source.folder.id, policy, source.revision)
                if (!saved && current(scope)) showWriteFailure()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (current(scope)) showWriteFailure()
            } finally {
                saving = false
                if (isAdded) refresh.value++
            }
        }
    }

    private fun showWriteFailure() =
        Toast.makeText(requireContext(), R.string.library_metadata_folder_save_failed, Toast.LENGTH_SHORT).show()

    private fun showStatus(message: Int, retry: Boolean = false) = render {
        addPreference(Preference(context).apply {
            setTitle(if (retry) R.string.library_metadata_folders_retry else message)
            if (retry) setSummary(message)
            isPersistent = false
            isIconSpaceReserved = false
            isSelectable = retry
            if (retry) setOnPreferenceClickListener { refresh.value++; true }
        })
    }

    private fun render(content: PreferenceScreen.() -> Unit) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            content()
            applySummaryColors()
        }
    }

    companion object {
        internal const val FOLDER_DETAIL = "folder_metadata_detail"
        internal const val FOLDER_ID = "folder_metadata_id"
        internal const val FOLDER_OWNER = "folder_metadata_owner"
        private const val AUTOMATIC = "folder_metadata_automatic"
        private const val SOURCES = "folder_metadata_sources"
        private const val ADD_SOURCES = "folder_metadata_add_sources"
    }
}
