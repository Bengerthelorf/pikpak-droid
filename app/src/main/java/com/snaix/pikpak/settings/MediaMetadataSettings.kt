package com.snaix.pikpak.settings

import android.content.Context
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatImageButton
import androidx.lifecycle.lifecycleScope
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
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    inputType = InputType.TYPE_CLASS_TEXT or variation
    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    isSaveEnabled = false
    setSingleLine()
    setHint(hint)
    filters = arrayOf(InputFilter.LengthFilter(4096))
}

private const val FOLLOW_APP = "app"
private const val PROVIDER = "metadata_provider"
private const val TMDB_TEST = "metadata_tmdb_test"
private const val REMOTE_MODE = "metadata_remote_mode"
private const val REMOTE_TOKEN = "metadata_remote_token"
private const val DEVICE_TEST = "metadata_local_test"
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
    private val localResults = mutableMapOf<DeviceSource, LookupStatus>()
    private val siteSettings = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data ?: return@registerForActivityResult
        val source = data.deviceSource
        localResults.remove(source)
        data.getStringExtra("status")?.let { localResults[source] = LookupStatus.valueOf(it) }
        updateRows()
    }
    private var remoteResult: String? = null
    private var localTest: Job? = null
    private var remoteTest: Job? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            when (provider) {
                LibraryMetadataProvider.Tmdb -> addTmdbSettings()
                LibraryMetadataProvider.MetaTube -> addMetaTubeSettings()
                LibraryMetadataProvider.ThePornDb -> addThePornDbSettings()
                else -> addSources()
            }
            applySummaryColors()
        }
        updateRows()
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
        category(R.string.metadata_local_section).apply {
            modeSwitch(DEVICE_MODE, R.string.metadata_device, store::selectDevice)
            preferenceManager.preferenceComparisonCallback = PreferenceManager.SimplePreferenceComparisonCallback()
            modeSwitch(PARALLEL_SITES, R.string.metadata_parallel_sites) { store.parallelSites = it }
            findPreference<Preference>(PARALLEL_SITES)?.setSummary(R.string.metadata_parallel_sites_hint)
            addDeviceSources()
            metadataAction(DEVICE_TEST, R.string.metadata_test_connection) { testConnection(true) }
        }
        category(R.string.metadata_remote_section).apply {
            modeSwitch(REMOTE_MODE, R.string.metadata_remote, store::setRemote)
            metadataAction(METATUBE_SETUP, R.string.metadata_metatube_server) { editConnection(false) }
            metadataAction(REMOTE_TOKEN, R.string.metadata_metatube_token) { editConnection(true) }
            metadataAction(METATUBE_TEST, R.string.metadata_test_connection) { testConnection(false) }
            metadataAction(METATUBE_DISCONNECT, R.string.metadata_metatube_disconnect, ::confirmDisconnect)
        }
        category(R.string.metadata_common_section).addConcurrencySetting()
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
            setDefaultValue(METATUBE_LIBRARY_DEFAULT_LOOKUPS.toString())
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
        if (provider == LibraryMetadataProvider.MetaTube) {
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
        DeviceSource.entries.forEach { source ->
            findPreference<MetadataProviderPreference>(source.key)?.apply {
                render(true, source in store.sources, source.description)
                val host = DeviceSites.read(context).hosts.getValue(source)
                summary = localResults[source]?.let { "$host · ${getString(it.label)}" } ?: host
                isEnabled = store.device && !running && localTest?.isActive != true
            }
        }
        findPreference<Preference>(DEVICE_TEST)?.isEnabled = store.device && !running && localTest?.isActive != true
        findPreference<SwitchPreferenceCompat>(REMOTE_MODE)?.apply {
            isChecked = store.remote
            isEnabled = !running
            summary = if (store.device && store.remote) getString(R.string.metadata_remote_fallback) else null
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
            isVisible = store.hasServer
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
                    siteSettings.launch(settingsIntent(context, SettingsSection.MetadataSite).putExtra("site", source.name))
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
                    if (enabled && source == DeviceSource.JavBus) {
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
        drag?.attachToRecyclerView(null)
        drag = null
        resetLocalTest()
        resetRemoteTest()
        super.onDestroyView()
    }

    private fun testConnection(device: Boolean) {
        if (device) {
            val sources = store.sources
            resetLocalTest()
            sources.forEach { localResults[it] = LookupStatus.Waiting }
            localTest = viewLifecycleOwner.lifecycleScope.launch {
                for (source in sources) {
                    localResults[source] = LookupStatus.Checking
                    updateRows()
                    localResults[source] = checkDeviceSource(source, DeviceSites.read(requireContext()))
                }
                for (source in sources) {
                    if (localResults[source] == LookupStatus.Verification && isResumed &&
                        requireActivity().verifySite(source) {
                            if (view != null) {
                                localTest = viewLifecycleOwner.lifecycleScope.launch {
                                    localResults[source] = LookupStatus.Checking
                                    updateRows()
                                    localResults[source] = checkDeviceSource(source, DeviceSites.read(requireContext()))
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
                val lines = linkedMapOf<String, String>()
                val message = try {
                    val report = MetaTubeClient(server).checkRemoteSources { name, status ->
                        lines[name] = "$name · ${getString(status.label)}"
                        remoteResult = lines.values.joinToString("\n")
                        updateRows()
                    }
                    val summary = report.results.entries.groupBy({ it.value }, { it.key }).entries.joinToString("  ") {
                        getString(it.key.label) + " " + it.value.joinToString("/")
                    }.ifEmpty { getString(R.string.lookup_missing) }
                    if (report.untested.isNotEmpty()) {
                        lines[""] = getString(R.string.lookup_untested, report.untested.size)
                    }
                    remoteResult = lines.values.joinToString("\n").ifEmpty { summary }
                    summary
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
        if (siteOrder.isEmpty()) return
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
        if (order != store.sourceOrder) {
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
