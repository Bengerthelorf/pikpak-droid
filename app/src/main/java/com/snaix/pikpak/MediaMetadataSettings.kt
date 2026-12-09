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
private const val TMDB_AUTOMATIC = "metadata_tmdb_automatic"
private const val METATUBE_SETUP = "metadata_metatube_setup"
private const val METATUBE_TEST = "metadata_metatube_test"
private const val METATUBE_DISCONNECT = "metadata_metatube_disconnect"

private val tmdbLanguages = listOf("en-US", "zh-CN", "zh-TW", "ja-JP")

internal fun tmdbMetadataLanguage(context: Context): String =
    context.appearancePreferences().getString(TMDB_METADATA_LANGUAGE, FOLLOW_APP)
        ?.takeIf { it in tmdbLanguages } ?: tmdbLanguage(AppLanguages.locale)

internal fun adultMetadataEnabled(context: Context): Boolean =
    context.appearancePreferences().getBoolean(ADULT_METADATA_ENABLED, false)

class MediaMetadataSettingsFragment : PreferenceFragmentCompat() {
    private val store by lazy { MetaTubeConfigStore(requireContext().applicationContext) }
    private val tmdb by lazy { TmdbCatalog(requireContext().applicationContext) }
    private var connection: MetaTubeConnection? = null
    private var connectionDialog: AlertDialog? = null
    private var running = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = APPEARANCE_PREFERENCES
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            settingsLink(SettingsSection.LibraryFolders)
            category(R.string.metadata_tmdb).apply {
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
                    addPreference(SwitchPreferenceCompat(context).apply {
                        key = TMDB_AUTOMATIC
                        setTitle(R.string.metadata_tmdb_automatic)
                        setSummary(R.string.metadata_tmdb_automatic_summary)
                        isPersistent = false
                        isIconSpaceReserved = false
                        setOnPreferenceChangeListener { _, enabled ->
                            runAction(failure = ::tmdbFailureText) {
                                withContext(Dispatchers.IO) { tmdb.setApplicationTokenEnabled(enabled == true) }
                            }
                            false
                        }
                    })
                } else {
                    metadataAction(SettingsSection.Tmdb.name, R.string.tmdb_token) {
                        context.startActivity(settingsIntent(context, SettingsSection.Tmdb))
                    }.setSummary(R.string.tmdb_settings_summary)
                }
            }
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
                metadataAction(METATUBE_SETUP, R.string.metadata_metatube_setup, ::editConnection)
                metadataAction(METATUBE_TEST, R.string.metadata_metatube_test, ::testConnection)
                metadataAction(METATUBE_DISCONNECT, R.string.metadata_metatube_disconnect, ::confirmDisconnect)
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
            applySummaryColors()
        }
        updateRows()
    }

    override fun onResume() {
        super.onResume()
        runAction(failure = { R.string.metadata_metatube_storage_error }) {
            connection = withContext(Dispatchers.IO) { store.read() }
        }
    }

    override fun onStop() {
        connectionDialog?.dismiss()
        super.onStop()
    }

    private fun updateRows(enabled: Boolean = adultMetadataEnabled(requireContext())) {
        findPreference<SwitchPreferenceCompat>(TMDB_AUTOMATIC)?.apply {
            isChecked = tmdb.applicationTokenEnabled
            isEnabled = !running
        }
        findPreference<SwitchPreferenceCompat>(ADULT_METADATA_ENABLED)?.isEnabled = !running
        findPreference<Preference>(METATUBE_SETUP)?.apply {
            setSummary(if (connection == null) R.string.metadata_metatube_setup_summary else R.string.metadata_metatube_configured)
            isEnabled = !running
        }
        findPreference<Preference>(METATUBE_TEST)?.isEnabled = enabled && connection != null && !running
        findPreference<Preference>(METATUBE_DISCONNECT)?.apply {
            isVisible = store.configured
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
        if (!adultMetadataEnabled(requireContext())) return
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
}

internal fun metaTubeFailureText(error: Exception): Int {
    if (error is SSLException) return R.string.metadata_metatube_tls_error
    return when ((error as? MetaTubeFailure)?.status) {
        401, 403 -> R.string.metadata_metatube_auth_error
        429 -> R.string.metadata_metatube_rate_limited
        else -> R.string.metadata_metatube_unavailable
    }
}
