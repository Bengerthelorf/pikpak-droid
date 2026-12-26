package com.snaix.pikpak.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceViewHolder
import androidx.preference.SeslSwitchPreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.*
import com.snaix.pikpak.library.metadata.*
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.library.theporndb.ThePornDbClient
import com.snaix.pikpak.library.theporndb.ThePornDbConfigStore
import com.snaix.pikpak.library.theporndb.ThePornDbFailure
import com.snaix.pikpak.library.theporndb.validThePornDbToken
import com.snaix.pikpak.library.tmdb.*
import com.snaix.pikpak.ui.*
import java.io.ByteArrayOutputStream
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val TMDB_METADATA_LANGUAGE = "tmdb_metadata_language"
internal const val ADULT_METADATA_ENABLED = "adult_metadata_enabled"

internal fun PreferenceGroup.metadataAction(id: String, label: Int, action: () -> Unit): Preference =
    Preference(context).apply {
        key = id
        setTitle(label)
        isPersistent = false
        isIconSpaceReserved = false
        setOnPreferenceClickListener { action(); true }
    }.also { addPreference(it) }

internal fun Context.metadataConnectionField(variation: Int, hint: Int) = AppCompatEditText(this).apply {
    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    configureSingleLineInput(InputType.TYPE_CLASS_TEXT or variation)
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    isSaveEnabled = false
    setHint(hint)
    filters = arrayOf(InputFilter.LengthFilter(4096))
}

private const val FOLLOW_APP = "app"
private const val PROVIDER = "metadata_provider"
private const val TMDB_TEST = "metadata_tmdb_test"
private const val REMOTE_MODE = "metadata_remote_mode"
private const val REMOTE_TOKEN = "metadata_remote_token"
private const val DEVICE_TEST = "metadata_local_test"
private const val SOURCE_IMPORT = "metadata_source_import"
private const val PARALLEL_SITES = "metadata_parallel_sites"
private const val DEVICE_MODE = "metadata_device_mode"
private const val METATUBE_SETUP = "metadata_metatube_setup"
private const val METATUBE_TEST = "metadata_metatube_test"
private const val METATUBE_DISCONNECT = "metadata_metatube_disconnect"
private const val THEPORNDB_SETUP = "metadata_theporndb_setup"
private const val THEPORNDB_TEST = "metadata_theporndb_test"
private const val THEPORNDB_DISCONNECT = "metadata_theporndb_disconnect"

private val tmdbLanguages = listOf("en-US", "zh-CN", "zh-TW", "ja-JP")

internal fun tmdbMetadataLanguage(context: Context): String =
    context.appearancePreferences().getString(TMDB_METADATA_LANGUAGE, FOLLOW_APP)
        ?.takeIf { it in tmdbLanguages } ?: tmdbLanguage(AppLanguages.locale)

internal fun adultMetadataEnabled(context: Context): Boolean =
    context.appearancePreferences().getBoolean(ADULT_METADATA_ENABLED, false)

class MediaMetadataSettingsFragment : PreferenceFragmentCompat() {
    private val provider get() = arguments?.getString(PROVIDER)?.let(LibraryMetadataProvider::fromId)
    private val store by lazy { MetaTubeConfigStore(requireContext().applicationContext) }
    private val thePornDbStore by lazy { ThePornDbConfigStore(requireContext().applicationContext) }
    private val tmdb by lazy { TmdbCatalog(requireContext().applicationContext) }
    private var connection: MetaTubeConnection? = null
    private var connectionDialog: AlertDialog? = null
    private var running = false
    private val localResults = mutableMapOf<DeviceSource, SourceHealth>()
    private val model get() = (requireActivity().application as DroidApplication).cloudModel
    private val accountOwner get() = model.accountSession()?.account?.dataScope
    private var displayedOwner: String? = null
    private var localGroup: PreferenceGroup? = null
    private var displayedCatalog = -1L
    private var catalogAction: String? = null
    private val sitesPage get() = arguments?.getBoolean("sites") == true
    private var importOwner: String? = null
    private val sourcePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val owner = importOwner
        importOwner = null
        if (uri != null && owner != null && accountOwner == owner) importSource(uri, owner)
    }
    private val siteSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data ?: return@registerForActivityResult
        if (data.getStringExtra("sourceOwner") != accountOwner) return@registerForActivityResult
        val source = data.deviceSource(requireContext()) ?: return@registerForActivityResult
        localResults.remove(source)
        data.getStringExtra("status")?.let {
            localResults[source] = SourceHealth(LookupStatus.valueOf(it), data.getLongExtra("elapsed", -1L).takeIf { ms -> ms >= 0 })
        }
        updateRows()
    }
    private var remoteResult: String? = null


    private fun remoteSample(server: MetaTubeConnection): SourceTest? =
        SourceCatalog.preferences(requireContext()).getString(serverTestKey(server), null)?.let {
            SourceTest.parse(org.json.JSONObject(it))
        }

    private fun editRemoteTest() {
        val server = connection ?: return
        val prefs = SourceCatalog.preferences(requireContext())
        connectionDialog = requireContext().testEditor(remoteSample(server), null) { sample ->
            if (server == connection && prefs === SourceCatalog.preferences(requireContext())) {
                prefs.edit().putString(serverTestKey(server), sample?.json()?.toString()).apply()
                resetRemoteTest()
                updateRows()
            }
        }
    }
    private var localTest: Job? = null
    private var remoteTest: Job? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        importOwner = savedInstanceState?.getString(SOURCE_IMPORT)
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            when (provider) {
                LibraryMetadataProvider.Tmdb -> addTmdbSettings()
                LibraryMetadataProvider.MetaTube -> addMetaTubeSettings()
                LibraryMetadataProvider.ThePornDb -> addThePornDbSettings()
                else -> {
                    addSources()
                    addLibraryDisplay()
                }
            }
            applySummaryColors()
        }
        updateRows()
    }

    private fun PreferenceGroup.addLibraryDisplay() {
        category(R.string.settings_library_display_category).apply {
            addPreference(SwitchPreferenceCompat(context).apply {
                key = LIBRARY_NSFW_IN_WATCHING
                setTitle(R.string.library_nsfw_in_watching)
                setDefaultValue(false)
                isIconSpaceReserved = false
            })
            addPreference(SwitchPreferenceCompat(context).apply {
                key = LIBRARY_NSFW_EXPANDED_DEFAULT
                setTitle(R.string.library_nsfw_expanded_default)
                setDefaultValue(false)
                isIconSpaceReserved = false
            })
        }
    }

    private fun PreferenceGroup.addSources() {
        settingsLink(SettingsSection.LibraryFolders)
        providerRow(SettingsSection.MetadataTmdb, ::tmdbConfigured, ::tmdbFailureText, tmdb::setApplicationTokenEnabled)
        category(R.string.metadata_adult_category).apply {
            addPreference(SwitchPreferenceCompat(context).apply {
                key = ADULT_METADATA_ENABLED
                setTitle(R.string.metadata_adult_enabled)
                setSummary(R.string.metadata_adult_summary)
                setDefaultValue(false)
                isIconSpaceReserved = false
                setOnPreferenceChangeListener { _, enabled ->
                    updateRows(enabled == true)
                    true
                }
            })
            providerRow(SettingsSection.MetadataMetaTube, { adultMetadataEnabled(context) && store.configured },
                { R.string.metadata_metatube_storage_error }, store::setEnabled)
            providerRow(SettingsSection.MetadataThePornDb, { adultMetadataEnabled(context) && thePornDbStore.configured },
                { R.string.metadata_theporndb_storage_error }, thePornDbStore::setEnabled)
        }
    }

    private fun PreferenceGroup.providerRow(section: SettingsSection, available: () -> Boolean,
                                            failure: (Exception) -> Int, setEnabled: (Boolean) -> Unit) {
        addPreference(MetadataProviderPreference(context).apply {
            key = section.name
            setTitle(section.title)
            isPersistent = false
            icon = context.icon(section.icon, context.accentColor())
            setOnPreferenceClickListener {
                context.startActivity(settingsIntent(context, section))
                true
            }
            setOnPreferenceChangeListener { _, enabled ->
                if (available()) runAction(failure = failure) {
                    withContext(Dispatchers.IO) { setEnabled(enabled == true) }
                    WorkspaceWidget.refresh(requireContext())
                }
                false
            }
        })
    }

    private fun PreferenceGroup.addTmdbSettings() {
        addPreference(ListPreference(context).apply {
            key = TMDB_METADATA_LANGUAGE
            setTitle(R.string.metadata_tmdb_language)
            setDialogTitle(R.string.metadata_tmdb_language)
            entries = arrayOf(getString(R.string.metadata_language_follow_app), "English", "简体中文", "繁體中文", "日本語")
            entryValues = (listOf(FOLLOW_APP) + tmdbLanguages).toTypedArray()
            setDefaultValue(FOLLOW_APP)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })
        if (tmdb.hasApplicationToken) {
            metadataAction(TMDB_TEST, R.string.metadata_test_connection) {
                runAction(R.string.tmdb_connected, failure = ::tmdbFailureText) {
                    val token = withContext(Dispatchers.IO) { tmdb.token(includePaused = true) } ?: throw TmdbFailure(401)
                    TmdbClient().check(token)
                }
            }
        } else {
            metadataAction(SettingsSection.Tmdb.name, R.string.tmdb_token) {
                context.startActivity(settingsIntent(context, SettingsSection.Tmdb))
            }.setSummary(R.string.tmdb_settings_summary)
        }
    }

    private fun PreferenceGroup.addMetaTubeSettings() {
        preferenceManager.preferenceComparisonCallback = PreferenceManager.SimplePreferenceComparisonCallback()
        displayedOwner = accountOwner
        displayedCatalog = SourceCatalog.changes.value
        if (sitesPage) {
            addPreference(Preference(context).apply {
                isSelectable = false
                isIconSpaceReserved = false
                setSummary(R.string.local_engine)
            })
            category(R.string.native_engine).apply {
                metadataAction(NativeMetaTube.MOVIES, R.string.native_movies, ::chooseNativeProviders)
                addPreference(SwitchPreferenceCompat(context).apply {
                    key = NativeMetaTube.ACTORS
                    isPersistent = false
                    isIconSpaceReserved = false
                    setTitle(R.string.native_actors)
                    setSummary(R.string.native_actor_note)
                    setOnPreferenceChangeListener { _, value ->
                        val owner = accountOwner ?: return@setOnPreferenceChangeListener false
                        val selected = store.nativeMovies
                        runAction {
                            withContext(Dispatchers.IO) { store.setNative(selected, value == true, owner) }
                        }
                        false
                    }
                })
            }
            localGroup = category(R.string.json_engine).also { it.addLocalSettings() }
            return
        }
        category(R.string.metadata_local_section).apply {
            modeSwitch(DEVICE_MODE, R.string.metadata_device, store::selectDevice)
            metadataAction("sites", R.string.local_sites) {
                startActivity(settingsIntent(context, SettingsSection.MetadataSites))
            }
        }
        category(R.string.metadata_remote_section).apply {
            modeSwitch(REMOTE_MODE, R.string.metadata_remote, store::setRemote)
            metadataAction(METATUBE_SETUP, R.string.metadata_metatube_server) { editConnection(false) }
            metadataAction(REMOTE_TOKEN, R.string.metadata_metatube_token) { editConnection(true) }
            metadataAction("remote_sample", R.string.test_sample, ::editRemoteTest)
            metadataAction(METATUBE_TEST, R.string.metadata_test_connection) { testConnection(false) }
            metadataAction(METATUBE_DISCONNECT, R.string.metadata_metatube_disconnect, ::confirmDisconnect)
        }
        category(R.string.metadata_common_section).apply {
            modeSwitch(PARALLEL_SITES, R.string.metadata_parallel_sites) { store.parallelSites = it }
            findPreference<Preference>(PARALLEL_SITES)?.setSummary(R.string.local_parallel_hint)
            addConcurrencySetting()
        }
        category(R.string.settings_sync).apply {
            metadataAction("sync_settings", R.string.manage_sync) {
                startActivity(settingsIntent(context, SettingsSection.Sync).putExtra("focusPreference", "personal_options"))
            }
        }
    }

    private fun chooseNativeProviders() {
        val owner = accountOwner ?: return
        val names = NativeMetaTube.hosts.keys.toList()
        val selected = store.nativeMovies
        val checked = BooleanArray(names.size) { names[it] in selected }
        AlertDialog.Builder(requireContext()).setTitle(R.string.native_movies)
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, index, value -> checked[index] = value }
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_done) { _, _ ->
                if (accountOwner != owner) return@setPositiveButton
                val updated = names.filterIndexed { index, _ -> checked[index] }.toSet()
                if (updated == selected) return@setPositiveButton
                fun save() {
                    if (accountOwner != owner) return
                    val actors = store.nativeActors
                    runAction {
                        withContext(Dispatchers.IO) { store.setNative(updated, actors, owner) }
                    }
                }
                val added = updated - selected
                if (added.isEmpty()) save() else {
                    AlertDialog.Builder(requireContext()).setTitle(R.string.native_enable)
                        .setMessage(getString(R.string.native_confirm, added.joinToString(" · ")))
                        .setNegativeButton(R.string.ui_cancel, null)
                        .setPositiveButton(R.string.ui_ok) { _, _ -> save() }.show()
                }
            }.show()
    }

    private fun PreferenceGroup.addLocalSettings() {
        metadataAction(SOURCE_IMPORT, R.string.metadata_source_import) {
            val owner = accountOwner ?: return@metadataAction
            val choices = arrayOf(getString(R.string.rule_file), getString(R.string.rule_paste))
            AlertDialog.Builder(requireContext()).setTitle(R.string.metadata_source_import)
                .setItems(choices) { _, index ->
                    if (owner != accountOwner) return@setItems
                    if (index == 1) {
                        pasteSource(owner)
                    } else {
                        importOwner = owner
                        try {
                            sourcePicker.launch(arrayOf("application/json", "text/json", "text/plain", "application/octet-stream"))
                        } catch (_: ActivityNotFoundException) {
                            importOwner = null
                            Toast.makeText(context, R.string.ui_picker_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }.show()
        }.apply {
            icon = context.icon(Symbol.Plus, context.accentColor())
            isIconSpaceReserved = true
        }
        addDeviceSources()
        metadataAction(DEVICE_TEST, R.string.test_enabled) { testConnection(true) }
    }

    private fun pasteSource(owner: String) {
        val editor = AppCompatEditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setHint(R.string.rule_paste_hint)
            minLines = 5
            maxLines = 12
            isSaveEnabled = false
            setTextSize(14f)
        }
        val dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.rule_paste)
            .setView(editor).setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_ok, null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        submit.isEnabled = false
        editor.doAfterTextChanged {
            editor.error = null
            submit.isEnabled = !it.isNullOrBlank()
        }
        submit.setOnClickListener {
            if (owner != accountOwner) return@setOnClickListener dialog.dismiss()
            val rule = editor.text.toString()
            if (rule.length > SourceCatalog.MAX_RULE_BYTES || rule.toByteArray().size > SourceCatalog.MAX_RULE_BYTES) {
                editor.error = getString(R.string.metadata_source_size_limit, SourceCatalog.MAX_RULE_BYTES / 1024)
                return@setOnClickListener
            }
            fun busy(value: Boolean) {
                submit.isEnabled = !value
                cancel.isEnabled = !value
                editor.isEnabled = !value
                dialog.setCancelable(!value)
            }
            busy(true)
            // Keep the editor and selection on parse failure or cancelled replacement.
            importSource(null, owner, rule) { saved ->
                if (saved || view == null || owner != accountOwner) dialog.dismiss()
                else if (dialog.isShowing) busy(false)
            }
        }
    }

    private fun importSource(uri: Uri?, owner: String, pasted: String? = null, finished: ((Boolean) -> Unit)? = null) {
        val context = requireContext().applicationContext
        catalogAction = SOURCE_IMPORT
        updateRows()
        viewLifecycleOwner.lifecycleScope.launch {
            var saved = false
            try {
                val incoming = withContext(Dispatchers.IO) {
                    if (pasted != null) {
                        require(pasted.toByteArray().size <= SourceCatalog.MAX_RULE_BYTES) {
                            context.getString(R.string.metadata_source_size_limit, SourceCatalog.MAX_RULE_BYTES / 1024)
                        }
                        return@withContext pasted
                    }
                    val raw = context.contentResolver.openInputStream(requireNotNull(uri))?.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            require(out.size() + count <= SourceCatalog.MAX_RULE_BYTES) {
                                context.getString(R.string.metadata_source_size_limit, SourceCatalog.MAX_RULE_BYTES / 1024)
                            }
                            out.write(buffer, 0, count)
                        }
                        out.toByteArray().decodeToString(throwOnInvalidSequence = true)
                    } ?: throw IllegalArgumentException(context.getString(R.string.metadata_source_read_failed))
                    raw
                }
                if (accountOwner != owner) return@launch
                com.snaix.pikpak.library.metatube.checkRuleJsonDepth(incoming)
                val updated = org.json.JSONObject(incoming)
                val id = updated.getString("id")
                val old = SourceCatalog.localCustom(context, owner)[id]
                if (old != null && old != incoming) {
                    val prior = org.json.JSONObject(old)
                    val fields = (prior.keys().asSequence().toSet() + updated.keys().asSequence().toSet())
                        .filter { prior.opt(it)?.toString() != updated.opt(it)?.toString() }
                    if (fields.isNotEmpty()) {
                        val answer = kotlinx.coroutines.CompletableDeferred<Boolean>()
                        val box = AlertDialog.Builder(requireContext()).setTitle(R.string.metadata_source_import)
                            .setMessage(getString(R.string.rule_replace, id, fields.joinToString().take(240)))
                            .setPositiveButton(R.string.ui_ok) { _, _ -> answer.complete(true) }
                            .setNegativeButton(R.string.ui_cancel, null).setOnDismissListener { answer.complete(false) }.show()
                        try { if (!answer.await()) return@launch } finally { box.dismiss() }
                    }
                }
                val source = withContext(Dispatchers.IO) {
                    synchronized(SourceCatalog) {
                        check(SourceCatalog.localCustom(context, owner)[id] == old)
                        SourceCatalog.importRule(context, incoming, owner)
                    }
                }
                saved = true
                if (accountOwner == owner) Toast.makeText(context,
                    getString(R.string.metadata_source_imported, source.label), Toast.LENGTH_LONG).show()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (accountOwner == owner) {
                    // JSONException can echo the complete input, including private URL parameters.
                    val reason = if (error is org.json.JSONException) getString(R.string.rule_invalid_json)
                        else error.localizedMessage?.take(360)?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.metadata_source_read_failed)
                    AlertDialog.Builder(requireContext()).setTitle(R.string.metadata_source_import_failed)
                        .setMessage(reason)
                        .setPositiveButton(R.string.ui_ok, null).show()
                }
            } finally {
                catalogAction = null
                finished?.invoke(saved)
                if (view != null) updateRows()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SOURCE_IMPORT, importOwner)
    }

    private fun PreferenceGroup.modeSwitch(id: String, label: Int, change: (Boolean) -> Unit) {
        addPreference(SwitchPreferenceCompat(context).apply {
            key = id
            isPersistent = false
            isIconSpaceReserved = false
            setTitle(label)
            setOnPreferenceChangeListener { _, enabled ->
                runAction(failure = { R.string.metadata_metatube_storage_error }) {
                    if (id == REMOTE_MODE) resetRemoteTest() else resetLocalTest()
                    withContext(Dispatchers.IO) { change(enabled == true) }
                }
                false
            }
        })
    }

    private fun PreferenceGroup.addConcurrencySetting() {
        addPreference(ListPreference(context).apply {
            key = METATUBE_LIBRARY_CONCURRENCY
            setTitle(R.string.metadata_metatube_concurrency)
            setDialogTitle(R.string.metadata_metatube_concurrency)
            entries = metaTubeLibraryConcurrencyOptions.map {
                getString(R.string.metadata_metatube_concurrency_count, it)
            }.toTypedArray()
            entryValues = metaTubeLibraryConcurrencyOptions.map(Int::toString).toTypedArray()
            isPersistent = false
            value = metaTubeLibraryLookups(context).toString()
            setOnPreferenceChangeListener { _, selected ->
                SourceCatalog.preferences(context).edit().putString(key, selected as String).apply()
                true
            }
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            isIconSpaceReserved = false
        })
    }

    private fun PreferenceGroup.addThePornDbSettings() {
        metadataAction(THEPORNDB_SETUP, R.string.metadata_theporndb_token, ::editThePornDbToken)
        metadataAction(THEPORNDB_TEST, R.string.metadata_test_connection, ::testThePornDbConnection)
        metadataAction(THEPORNDB_DISCONNECT, R.string.metadata_theporndb_disconnect, ::confirmThePornDbDisconnect)
    }

    override fun onResume() {
        super.onResume()
        updateRows()
        if (provider == LibraryMetadataProvider.MetaTube && !sitesPage) {
            runAction(failure = { R.string.metadata_metatube_storage_error }) {
                connection = withContext(Dispatchers.IO) { store.read() }
            }
        }
    }

    override fun onStop() {
        connectionDialog?.dismiss()
        super.onStop()
    }

    private fun tmdbConfigured() = tmdb.credentialSource(includePaused = true) != TmdbCredentialSource.Local

    private fun updateRows(adultEnabled: Boolean = adultMetadataEnabled(requireContext())) {
        findPreference<SwitchPreferenceCompat>(ADULT_METADATA_ENABLED)?.isEnabled = !running
        findPreference<MetadataProviderPreference>(SettingsSection.MetadataTmdb.name)?.apply {
            val configured = tmdbConfigured()
            render(configured, tmdb.hasToken(), when {
                !configured -> R.string.metadata_theporndb_setup_summary
                tmdb.hasToken() -> R.string.metadata_tmdb_automatic_summary
                else -> R.string.metadata_matching_paused
            })
        }
        findPreference<MetadataProviderPreference>(SettingsSection.MetadataMetaTube.name)?.apply {
            render(adultEnabled && store.configured, adultEnabled && store.active, when {
                store.active && store.device && store.remote && store.hasServer -> R.string.metadata_both
                !store.configured && (store.hasServer || store.sources.isNotEmpty()) -> R.string.metadata_matching_paused
                !store.configured -> R.string.metadata_metatube_setup_summary
                !adultEnabled -> R.string.metadata_adult_off
                store.active && store.device -> R.string.metadata_device
                store.active -> R.string.metadata_metatube_configured
                else -> R.string.metadata_matching_paused
            })
        }
        findPreference<MetadataProviderPreference>(SettingsSection.MetadataThePornDb.name)?.apply {
            render(adultEnabled && thePornDbStore.configured, adultEnabled && thePornDbStore.active, when {
                !thePornDbStore.configured -> R.string.metadata_theporndb_setup_summary
                !adultEnabled -> R.string.metadata_adult_off
                thePornDbStore.active -> R.string.metadata_theporndb_configured
                else -> R.string.metadata_matching_paused
            })
        }
        findPreference<Preference>(TMDB_TEST)?.isEnabled = !running
        findPreference<SwitchPreferenceCompat>(DEVICE_MODE)?.apply {
            isChecked = store.device
            isEnabled = !running
        }
        findPreference<SwitchPreferenceCompat>(PARALLEL_SITES)?.apply {
            isChecked = store.parallelSites
            isEnabled = store.device && !running
        }
        if (provider == LibraryMetadataProvider.MetaTube) {
            val config = DeviceSites.read(requireContext())
            val selected = store.sources
            val device = store.device
            siteOrder.forEach { source ->
                findPreference<MetadataProviderPreference>(source.key)?.apply {
                    render(accountOwner != null, source in selected, source.description)
                    val host = config.hosts[source] ?: source.defaultHost
                    summary = localResults[source]?.let { getString(it.status.label) } ?: host
                    isEnabled = !running && catalogAction == null && localTest?.isActive != true
                }
            }
            findPreference<ListPreference>(METATUBE_LIBRARY_CONCURRENCY)?.value = metaTubeLibraryLookups(requireContext()).toString()
            val available = accountOwner != null && !running && catalogAction == null
            findPreference<Preference>(SOURCE_IMPORT)?.isEnabled = available
            findPreference<Preference>("sites")?.apply {
                isVisible = true
                val nativeCount = selected.count { it.nativeName != null }
                summary = when {
                    selected.isEmpty() -> getString(R.string.local_sites_hint)
                    nativeCount > 0 -> getString(R.string.local_sites_counts, selected.size - nativeCount, nativeCount)
                    else -> selected.joinToString(" · ", limit = 4) { it.label }
                }
            }
            findPreference<Preference>(NativeMetaTube.MOVIES)?.apply {
                isEnabled = available
                summary = getString(R.string.native_count, store.nativeMovies.size, NativeMetaTube.hosts.size)
            }
            findPreference<SwitchPreferenceCompat>(NativeMetaTube.ACTORS)?.apply {
                isEnabled = available
                isChecked = store.nativeActors
            }
        }
        findPreference<Preference>(DEVICE_TEST)?.isEnabled =
            store.device && store.sources.any { it.nativeName == null } && !running && catalogAction == null && localTest?.isActive != true
        findPreference<SwitchPreferenceCompat>(REMOTE_MODE)?.apply {
            isChecked = store.remote
            isEnabled = !running
            summary = if (store.device && store.remote) getString(R.string.metadata_remote_fallback) else null
        }
        for (key in listOf(METATUBE_SETUP, REMOTE_TOKEN, METATUBE_TEST, "remote_sample")) {
            findPreference<Preference>(key)?.isVisible = store.remote
        }
        findPreference<Preference>("remote_sample")?.apply {
            isEnabled = store.hasServer && !running && remoteTest?.isActive != true
            summary = connection?.let(::remoteSample)?.query ?: getString(R.string.test_connection_only)
        }
        findPreference<Preference>(METATUBE_SETUP)?.apply {
            summary = connection?.endpoint?.host
            isEnabled = store.remote && !running
        }
        findPreference<Preference>(REMOTE_TOKEN)?.apply {
            summary = if (connection?.token.isNullOrEmpty()) null else "••••••••"
            isEnabled = store.remote && !running
        }
        findPreference<Preference>(METATUBE_TEST)?.apply {
            summary = remoteResult
            isEnabled = store.remote && store.hasServer && !running && remoteTest?.isActive != true
        }
        findPreference<Preference>(METATUBE_DISCONNECT)?.apply {
            isVisible = store.hasServer && store.remote
            isEnabled = store.remote && !running
        }
        findPreference<Preference>(THEPORNDB_SETUP)?.apply {
            setSummary(if (thePornDbStore.configured) R.string.metadata_theporndb_configured else R.string.metadata_theporndb_setup_summary)
            isEnabled = !running
        }
        findPreference<Preference>(THEPORNDB_TEST)?.isEnabled = thePornDbStore.configured && !running
        findPreference<Preference>(THEPORNDB_DISCONNECT)?.apply {
            isVisible = thePornDbStore.configured
            isEnabled = !running
        }
    }

    private fun editConnection(focusToken: Boolean) {
        val context = requireContext()
        val existing = connection
        val server = context.metadataConnectionField(InputType.TYPE_TEXT_VARIATION_URI, R.string.metadata_metatube_server).apply {
            setText(existing?.endpoint?.toString().orEmpty())
        }
        val token = context.metadataConnectionField(InputType.TYPE_TEXT_VARIATION_PASSWORD, R.string.metadata_metatube_token)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.metadata_metatube_setup)
            .setMessage(R.string.metadata_metatube_dialog_help)
            .setView(context.column().apply {
                setPaddingRelative(context.dp(24), 0, context.dp(24), 0)
                addFullWidth(server)
                addFullWidth(token)
            })
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_save, null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            server.text?.clear()
            token.text?.clear()
            connectionDialog = null
        }
        connectionDialog = dialog
        dialog.show()
        (if (focusToken) token else server).requestFocus()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val endpoint = metaTubeEndpoint(server.text.toString().trim())
            if (endpoint == null) {
                server.error = getString(R.string.metadata_metatube_invalid_endpoint)
                return@setOnClickListener
            }
            val enteredToken = token.text.toString().trim()
            if (!validMetaTubeToken(enteredToken)) {
                token.error = getString(R.string.metadata_metatube_invalid_token)
                return@setOnClickListener
            }
            val saved = MetaTubeConnection(endpoint, enteredToken.ifEmpty { null }
                ?: existing?.takeIf { it.endpoint == endpoint }?.token)
            dialog.dismiss()
            runAction(R.string.metadata_metatube_saved, failure = { R.string.metadata_metatube_storage_error }) {
                withContext(Dispatchers.IO) { store.save(saved) }
                resetRemoteTest()
                connection = saved
            }
        }
    }

    private fun PreferenceGroup.addDeviceSources() {
        siteOrder = store.sourceOrder
        siteOrder.forEach { source ->
            addPreference(MetadataProviderPreference(context, source).apply {
                setOnPreferenceClickListener {
                    val health = localResults[source]
                    siteSettings.launch(settingsIntent(context, SettingsSection.MetadataSite)
                        .putExtra("status", health?.status?.name).putExtra("elapsed", health?.elapsedMillis ?: -1L)
                        .putExtra("site", source.name).putExtra("sourceOwner", accountOwner))
                    true
                }
                key = source.key
                isPersistent = false
                isIconSpaceReserved = false
                title = source.label
                setSummary(source.description)
                setOnPreferenceChangeListener { _, value ->
                    val enabled = value == true
                    fun save() = runAction(failure = { R.string.metadata_metatube_storage_error }) {
                        resetLocalTest()
                        withContext(Dispatchers.IO) { store.setSource(source, enabled) }
                    }
                    if (enabled && source == DeviceSource.JavBus && source.trustedBuiltin) {
                        AlertDialog.Builder(requireContext()).setTitle(source.label)
                            .setMessage(R.string.metadata_device_age)
                            .setNegativeButton(R.string.ui_cancel, null)
                            .setPositiveButton(R.string.ui_ok) { _, _ -> save() }.show()
                    } else save()
                    false
                }
            })
        }
    }

    private fun resetLocalTest() {
        localTest?.cancel()
        localTest = null
        localResults.clear()
    }

    private fun resetRemoteTest() {
        remoteTest?.cancel()
        remoteTest = null
        remoteResult = null
    }

    override fun onDestroyView() {
        connectionDialog?.dismiss()
        connectionDialog = null
        drag?.attachToRecyclerView(null)
        drag = null
        resetLocalTest()
        resetRemoteTest()
        super.onDestroyView()
    }

    private fun testConnection(device: Boolean) {
        if (device) {
            val sources = store.sources.filter { it.nativeName == null }
            resetLocalTest()
            sources.forEach { localResults[it] = SourceHealth(LookupStatus.Waiting) }
            localTest = viewLifecycleOwner.lifecycleScope.launch {
                for (source in sources) {
                    if (source.test == null) {
                        localResults[source] = SourceHealth(LookupStatus.Unconfigured)
                        continue
                    }
                    localResults[source] = SourceHealth(LookupStatus.Checking)
                    updateRows()
                    localResults[source] = measureDeviceSource(source, DeviceSites.read(requireContext()))
                    updateRows()
                }
                for (source in sources) {
                    if (localResults[source]?.status == LookupStatus.Verification && isResumed &&
                        requireActivity().verifySite(source) {
                            if (view != null) {
                                localTest = viewLifecycleOwner.lifecycleScope.launch {
                                    localResults[source] = SourceHealth(LookupStatus.Checking)
                                    updateRows()
                                    localResults[source] = measureDeviceSource(source, DeviceSites.read(requireContext()))
                                }
                                finishTest(localTest!!)
                            }
                        }) break
                }
            }
            finishTest(localTest!!)
        } else {
            val server = connection ?: return
            resetRemoteTest()
            remoteResult = getString(R.string.lookup_checking)
            remoteTest = viewLifecycleOwner.lifecycleScope.launch {
                val message = try {
                    val status = MetaTubeClient(server).checkRemoteSources(remoteSample(server))
                    getString(status.label).also { remoteResult = it }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    getString(metaTubeFailureText(error)).also { remoteResult = it }
                }
                Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
            }
            finishTest(remoteTest!!)
        }
    }

    private fun finishTest(job: Job) {
        updateRows()
        job.invokeOnCompletion {
            if (isAdded && view != null && (job === localTest || job === remoteTest)) updateRows()
        }
    }

    private fun confirmDisconnect() {
        AlertDialog.Builder(requireContext()).setTitle(R.string.metadata_metatube_disconnect)
            .setMessage(R.string.metadata_metatube_disconnect_summary)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_ok) { _, _ ->
                runAction(failure = { R.string.metadata_metatube_storage_error }) {
                    withContext(Dispatchers.IO) { store.clear() }
                    resetRemoteTest()
                    connection = null
                }
            }.show()
    }

    private fun editThePornDbToken() {
        val context = requireContext()
        val token = context.metadataConnectionField(InputType.TYPE_TEXT_VARIATION_PASSWORD, R.string.metadata_theporndb_token)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.metadata_theporndb)
            .setMessage(R.string.metadata_theporndb_dialog_help)
            .setView(context.column().apply {
                setPaddingRelative(context.dp(24), 0, context.dp(24), 0)
                addFullWidth(token)
            })
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_save, null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            token.text?.clear()
            connectionDialog = null
        }
        connectionDialog = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val enteredToken = token.text.toString().trim()
            if (!validThePornDbToken(enteredToken)) {
                token.error = getString(R.string.metadata_theporndb_invalid_token)
                return@setOnClickListener
            }
            dialog.dismiss()
            runAction(R.string.metadata_theporndb_saved, failure = { R.string.metadata_theporndb_storage_error }) {
                withContext(Dispatchers.IO) { thePornDbStore.save(enteredToken) }
            }
        }
    }

    private fun testThePornDbConnection() {
        if (!thePornDbStore.configured) return
        runAction(R.string.metadata_theporndb_connected, failure = ::thePornDbFailureText) {
            val token = withContext(Dispatchers.IO) { thePornDbStore.read() }
            checkNotNull(token)
            ThePornDbClient(token).check()
        }
    }

    private fun confirmThePornDbDisconnect() {
        AlertDialog.Builder(requireContext()).setTitle(R.string.metadata_theporndb_disconnect)
            .setMessage(R.string.metadata_theporndb_disconnect_summary)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_ok) { _, _ ->
                runAction(failure = { R.string.metadata_theporndb_storage_error }) {
                    withContext(Dispatchers.IO) { thePornDbStore.clear() }
                }
            }.show()
    }

    private fun runAction(success: Int? = null, failure: (Exception) -> Int = ::metaTubeFailureText,
                          action: suspend () -> Unit) {
        if (running) return
        running = true
        updateRows()
        viewLifecycleOwner.lifecycleScope.launch {
            val result = try {
                action()
                success
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failure(error)
            } finally {
                running = false
                if (isAdded) updateRows()
            }
            if (result != null) context?.let { Toast.makeText(it, result, Toast.LENGTH_LONG).show() }
        }
    }

    internal companion object {
        fun provider(provider: LibraryMetadataProvider) = MediaMetadataSettingsFragment().apply {
            arguments = Bundle().apply { putString(PROVIDER, provider.id) }
        }
    }

    private var siteOrder = emptyList<DeviceSource>()
    private var drag: ItemTouchHelper? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (provider != LibraryMetadataProvider.MetaTube) return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                SourceCatalog.changes.collect { revision ->
                    if (displayedCatalog != revision) {
                        displayedCatalog = revision
                        if (displayedOwner != accountOwner) {
                            displayedOwner = accountOwner
                            resetRemoteTest()
                            connectionDialog?.dismiss()
                        }
                        resetLocalTest()
                        localGroup?.apply {
                            removeAll()
                            addLocalSettings()
                            applySummaryColors()
                        }
                    }
                    updateRows()
                }
            }
        }
        if (!sitesPage) return
        drag = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = false
            private fun site(holder: RecyclerView.ViewHolder) = holder.itemView.tag as? DeviceSource
            override fun canDropOver(list: RecyclerView, current: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
                site(target) != null
            override fun onMove(list: RecyclerView, source: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
                moveSite(site(source), siteOrder.indexOf(site(target)), save = false)
            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun clearView(list: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(list, holder)
                saveOrder()
            }
        }).also { it.attachToRecyclerView(listView) }
    }

    private fun moveSite(source: DeviceSource?, to: Int, save: Boolean): Boolean {
        val from = siteOrder.indexOf(source)
        if (from < 0 || to !in siteOrder.indices || from == to) return false
        siteOrder = siteOrder.toMutableList().apply { add(to, removeAt(from)) }
        // Keep the SESL preferences and their stable IDs, including the switch state.
        val rows = siteOrder.map { requireNotNull(findPreference<Preference>(it.key)) }
        val first = rows.minOf { it.order }
        rows.forEachIndexed { i, row -> row.order = first + i }
        if (save) saveOrder()
        return true
    }

    private fun saveOrder() {
        val order = siteOrder
        val current = store.sourceOrder
        if (order != current && order.toSet() == current.toSet()) {
            // SharedPreferences updates in memory synchronously, including for the next queued lookup.
            store.setSourceOrder(order)
        }
    }

    private inner class MetadataProviderPreference(context: Context, val site: DeviceSource? = null) : SeslSwitchPreferenceScreen(context) {
        private var toggleAvailable = false

        fun render(available: Boolean, active: Boolean, summary: Int) {
            if (toggleAvailable != available) {
                toggleAvailable = available
                notifyChanged()
            }
            isEnabled = !running
            isChecked = active
            setSummary(summary)
        }

        override fun onBindViewHolder(holder: PreferenceViewHolder) {
            super.onBindViewHolder(holder)
            // SESL uses different widgets for standard and large-font layouts.
            holder.findViewById(android.R.id.switch_widget)?.enableToggle()
            holder.findViewById(androidx.preference.R.id.switch_widget)?.enableToggle()
            holder.itemView.tag = site
            for (id in intArrayOf(androidx.preference.R.id.switch_divider_normal, androidx.preference.R.id.switch_divider_large)) {
                val divider = holder.findViewById(id) ?: continue
                val row = divider.parent as? LinearLayout ?: continue
                val existing = row.findViewWithTag<AppCompatImageButton>("site-order")
                if (existing == null && site == null) continue
                val handle = existing ?: run {
                    AppCompatImageButton(context).apply {
                        tag = "site-order"
                        setImageResource(R.drawable.ic_library_metadata_drag_handle)
                        selectableBackground(borderless = true)
                        row.addView(this, row.indexOfChild(divider), LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
                    }
                }
                handle.visibility = if (site != null && !store.parallelSites) View.VISIBLE else View.GONE
                if (site == null) continue
                handle.isEnabled = isEnabled
                handle.contentDescription = context.getString(R.string.library_metadata_move_source, site.label)
                handle.setOnLongClickListener {
                    drag?.startDrag(holder)
                    true
                }
                handle.setOnClickListener {
                    val index = siteOrder.indexOf(site)
                    it.offerSourceMove(index, siteOrder.size) { delta -> moveSite(site, index + delta, save = true) }
                }
            }
        }

        private fun View.enableToggle() {
            isEnabled = toggleAvailable && this@MetadataProviderPreference.isEnabled
            isFocusable = isEnabled
        }
    }
}

internal fun metaTubeFailureText(error: Exception): Int {
    if (error is MetaTubeFailure && (error.site || error.region)) return lookupFailure(error).label
    if (error is SSLException) return R.string.metadata_metatube_tls_error
    return when ((error as? MetaTubeFailure)?.status) {
        401, 403 -> R.string.metadata_metatube_auth_error
        429 -> R.string.metadata_metatube_rate_limited
        else -> R.string.metadata_metatube_unavailable
    }
}

private fun thePornDbFailureText(error: Exception): Int {
    if (error is SSLException) return R.string.metadata_metatube_tls_error
    if (error is java.security.GeneralSecurityException) return R.string.metadata_theporndb_storage_error
    return when ((error as? ThePornDbFailure)?.status) {
        401, 403 -> R.string.metadata_theporndb_auth_error
        429 -> R.string.metadata_metatube_rate_limited
        else -> R.string.metadata_theporndb_unavailable
    }
}
