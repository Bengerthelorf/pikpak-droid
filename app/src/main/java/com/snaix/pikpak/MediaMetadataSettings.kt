package com.snaix.pikpak

import android.content.Context
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceViewHolder
import androidx.preference.SeslSwitchPreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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

    private fun PreferenceGroup.sourceLanguage() {
        addPreference(Preference(context).apply {
            setTitle(R.string.metadata_source_language)
            setSummary(R.string.metadata_source_original)
            isSelectable = false
            isIconSpaceReserved = false
        })
    }

    private fun PreferenceGroup.addMetaTubeSettings() {
        sourceLanguage()
        metadataAction(METATUBE_SETUP, R.string.metadata_metatube_setup, ::editConnection)
        metadataAction(METATUBE_TEST, R.string.metadata_test_connection, ::testConnection)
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
        metadataAction(METATUBE_DISCONNECT, R.string.metadata_metatube_disconnect, ::confirmDisconnect)
    }

    private fun PreferenceGroup.addThePornDbSettings() {
        sourceLanguage()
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
                !store.configured -> R.string.metadata_metatube_setup_summary
                !adultEnabled -> R.string.metadata_adult_off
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
        findPreference<Preference>(METATUBE_SETUP)?.apply {
            setSummary(if (connection == null) R.string.metadata_metatube_setup_summary else R.string.metadata_metatube_configured)
            isEnabled = !running
        }
        findPreference<Preference>(METATUBE_TEST)?.isEnabled = connection != null && !running
        findPreference<Preference>(METATUBE_DISCONNECT)?.apply {
            isVisible = store.configured
            isEnabled = !running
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

    private fun editConnection() {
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
                connection = saved
            }
        }
    }

    private fun testConnection() {
        val configured = connection ?: return
        runAction(R.string.metadata_metatube_connected) { MetaTubeClient(configured).check() }
    }

    private fun confirmDisconnect() {
        AlertDialog.Builder(requireContext()).setTitle(R.string.metadata_metatube_disconnect)
            .setMessage(R.string.metadata_metatube_disconnect_summary)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_ok) { _, _ ->
                runAction(failure = { R.string.metadata_metatube_storage_error }) {
                    withContext(Dispatchers.IO) { store.clear() }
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

    private inner class MetadataProviderPreference(context: Context) : SeslSwitchPreferenceScreen(context) {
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
        }

        private fun View.enableToggle() {
            isEnabled = toggleAvailable && this@MetadataProviderPreference.isEnabled
            isFocusable = isEnabled
        }
    }
}

internal fun metaTubeFailureText(error: Exception): Int {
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
