package com.snaix.pikpak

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
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TmdbSettingsFragment : PreferenceFragmentCompat() {
    private val store by lazy { TmdbCatalog(requireContext().applicationContext) }
    private val client = TmdbClient()
    private val status get() = findPreference<Preference>("tmdb_token")
    private var running = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            if (store.hasApplicationToken) return@apply
            fun entry(id: String, label: Int, action: () -> Unit) {
                addPreference(Preference(context).apply {
                    key = id
                    setTitle(label)
                    isPersistent = false
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener { action(); true }
                })
            }
            entry("tmdb_token", R.string.tmdb_token, ::editToken)
            entry("tmdb_remove_custom", R.string.tmdb_remove_custom) {
                AlertDialog.Builder(requireContext()).setTitle(R.string.tmdb_remove_custom)
                    .setMessage(R.string.tmdb_remove_custom_summary).setNegativeButton(R.string.ui_cancel, null)
                    .setPositiveButton(R.string.ui_ok) { _, _ ->
                        runAction { withContext(Dispatchers.IO) { store.clearCustomToken() } }
                    }.show()
            }
            entry("tmdb_test", R.string.tmdb_test) {
                runAction(R.string.tmdb_connected) {
                    val token = withContext(Dispatchers.IO) { store.token() } ?: throw TmdbFailure(401)
                    client.check(token)
                }
            }
            entry("tmdb_clear", R.string.tmdb_clear) {
                AlertDialog.Builder(requireContext()).setTitle(R.string.tmdb_clear)
                    .setMessage(R.string.tmdb_clear_summary).setNegativeButton(R.string.ui_cancel, null)
                    .setPositiveButton(R.string.ui_ok) { _, _ ->
                        runAction(R.string.tmdb_cleared) { withContext(Dispatchers.IO) { store.clear() } }
                    }.show()
            }
            applySummaryColors()
        }
        updateRows()
    }

    private fun editToken() {
        val context = requireContext()
        val entry = AppCompatEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(4096))
            setHint(R.string.tmdb_token)
        }
        val dialog = AlertDialog.Builder(context).setTitle(R.string.tmdb_token)
            .setMessage(R.string.tmdb_token_help)
            .setView(context.column().apply {
                setPaddingRelative(context.dp(24), 0, context.dp(24), 0)
                addFullWidth(entry)
            })
            .setNegativeButton(R.string.ui_cancel, null).setPositiveButton(R.string.ui_save, null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { entry.text?.clear() }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val token = entry.text.toString().trim().removePrefix("Bearer ").trim()
            if (!validTmdbToken(token)) {
                entry.error = getString(R.string.tmdb_token_invalid)
                return@setOnClickListener
            }
            dialog.dismiss()
            runAction(R.string.tmdb_connected) {
                client.check(token)
                withContext(Dispatchers.IO) { store.save(token) }
            }
        }
    }

    private fun updateRows() {
        val source = store.credentialSource()
        status?.setSummary(when (source) {
            TmdbCredentialSource.Custom -> R.string.tmdb_configured
            TmdbCredentialSource.Application -> R.string.tmdb_online_title
            TmdbCredentialSource.Local -> R.string.tmdb_local
        })
        status?.isEnabled = !running
        findPreference<Preference>("tmdb_remove_custom")?.apply {
            isVisible = source == TmdbCredentialSource.Custom
            isEnabled = !running
        }
        findPreference<Preference>("tmdb_test")?.isEnabled = source != TmdbCredentialSource.Local && !running
        findPreference<Preference>("tmdb_clear")?.isEnabled = !running
    }

    override fun onResume() {
        super.onResume()
        updateRows()
    }

    private fun runAction(success: Int? = null, action: suspend () -> Unit) {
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
                tmdbFailureText(error)
            } finally {
                running = false
                if (isAdded) updateRows()
            }
            if (result != null) context?.let { Toast.makeText(it, result, Toast.LENGTH_LONG).show() }
        }
    }
}

internal fun tmdbFailureText(error: Exception) =
    if (error is javax.net.ssl.SSLHandshakeException) R.string.tmdb_tls_untrusted
    else when ((error as? TmdbFailure)?.status) {
        401, 403 -> R.string.tmdb_token_rejected
        429 -> R.string.tmdb_rate_limited
        else -> R.string.tmdb_unavailable
    }
