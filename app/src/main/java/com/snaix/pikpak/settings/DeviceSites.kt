package com.snaix.pikpak.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.R
import com.snaix.pikpak.applySummaryColors
import com.snaix.pikpak.library.metadata.LookupStatus
import com.snaix.pikpak.library.metadata.checkDeviceSource
import com.snaix.pikpak.library.metatube.DeviceSource
import com.snaix.pikpak.library.metatube.MetaTubeConfigStore
import com.snaix.pikpak.ui.dialogForm
import com.snaix.pikpak.ui.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val Intent.deviceSource get() = DeviceSource.entries.firstOrNull { it.name == getStringExtra("site") } ?: DeviceSource.Jav321

private val defaults = mapOf(DeviceSource.Jav321 to "www.jav321.com", DeviceSource.JavBus to "www.javbus.com", DeviceSource.MissAv to "missav.ai")
private val domain = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")
internal fun siteHost(input: String) = input.trim().lowercase().removePrefix("https://").removeSuffix("/")
    .takeIf { it.length <= 253 && domain.matches(it) && !it.endsWith(".localhost") && !it.endsWith(".local") }

internal fun siteAddress(site: DeviceSource, input: String): String? {
    val value = input.trim().lowercase().removePrefix("https://").removeSuffix("/")
    val host = siteHost(value.substringBefore('/')) ?: return null
    val path = value.removePrefix(host)
    return when {
        path.isEmpty() -> host
        site == DeviceSource.MissAv && path.matches(Regex("/(?:dm[0-9]{1,8}/)?ja")) -> value
        else -> null
    }
}

internal data class DeviceSites(val hosts: Map<DeviceSource, String> = defaults, val app: Context? = null) {
    fun origin(source: DeviceSource) = "https://${hosts.getValue(source).substringBefore('/')}"
    val missIndex get() = "https://" + hosts.getValue(DeviceSource.MissAv).let { if ('/' in it) it else "$it/ja" }

    // Re-arm the one-shot prompt only after parsing a fresh, usable result.
    // A dismissed or unsuccessful verification must never cause a retry loop.
    fun lookupSucceeded(site: DeviceSource) {
        val prefs = app?.appearancePreferences() ?: return
        val key = site.key + "_shown"
        if (prefs.getString(key, null) == hosts.getValue(site)) prefs.edit().remove(key).apply()
    }

    companion object {
        fun read(context: Context): DeviceSites {
            val prefs = context.appearancePreferences()
            val hosts = defaults.mapValues { (site, fallback) ->
                siteAddress(site, prefs.getString(site.key + "_host", null).orEmpty()) ?: fallback
            }
            return DeviceSites(hosts, context.applicationContext)
        }
    }
}

// WebView owns expiry. Never copy the cookie jar, site logins or gateway token.
internal fun clearanceCookie(address: String): String? = runCatching {
    CookieManager.getInstance().getCookie(address)?.split(';')?.map(String::trim)
        ?.firstOrNull { it.startsWith("cf_clearance=") && it.length > 13 }
}.getOrNull()

class DeviceSiteFragment : PreferenceFragmentCompat() {
    private val site get() = requireActivity().intent.deviceSource
    private val prefs get() = requireContext().appearancePreferences()
    private val sites get() = DeviceSites.read(requireContext())
    private val host get() = sites.hosts.getValue(site)
    private var dialog: AlertDialog? = null
    private var status: LookupStatus? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            metadataAction("address", R.string.site_address) { editHost() }
            metadataAction("reset", R.string.site_reset) { changeHost(defaults.getValue(site)) }
            metadataAction("test", R.string.metadata_test_connection) { test() }
            addPreference(SwitchPreferenceCompat(context).apply {
                key = site.key + "_prompt"
                isPersistent = false
                isIconSpaceReserved = false
                setTitle(R.string.site_prompt)
                setSummary(R.string.site_prompt_help)
                isChecked = prefs.getBoolean(key, true)
                setOnPreferenceChangeListener { _, value ->
                    prefs.edit().putBoolean(key, value == true).remove(site.key + "_shown").apply()
                    true
                }
            })
            metadataAction("verify", R.string.site_verify) {
                requireActivity().verifySite(site, automatic = false) { test() }
            }.setSummary(R.string.site_help)
            metadataAction("forget", R.string.site_forget) {
                prefs.edit().remove(site.key + "_browser").apply()
                changed()
            }
            applySummaryColors()
        }
        render()
    }

    private fun render() {
        val enabled = MetaTubeConfigStore(requireContext()).let { it.device && site in it.sources }
        preferenceScreen.isEnabled = status != LookupStatus.Checking
        findPreference<Preference>("address")!!.summary = host
        findPreference<Preference>("reset")!!.isVisible = host != defaults[site]
        findPreference<Preference>("test")!!.apply {
            isEnabled = enabled
            setSummary(status?.label ?: site.description)
        }
        findPreference<Preference>("verify")!!.isEnabled = enabled
        findPreference<Preference>("forget")!!.isVisible = prefs.contains(site.key + "_browser")
    }

    private fun report(value: LookupStatus?) {
        status = value
        requireActivity().setResult(Activity.RESULT_OK, Intent().putExtra("site", site.name)
            .putExtra("status", value?.takeUnless { it == LookupStatus.Checking }?.name))
        render()
    }

    private fun changed() {
        MetaTubeConfigStore.invalidateMetadata()
        report(null)
    }

    private fun changeHost(value: String) {
        if (value == host) return
        prefs.edit().putString(site.key + "_host", value).remove(site.key + "_browser").remove(site.key + "_shown").apply()
        changed()
    }

    private fun editHost() {
        val context = requireContext()
        val input = context.metadataConnectionField(InputType.TYPE_TEXT_VARIATION_URI, R.string.site_address).apply {
            setText(host)
            setSelectAllOnFocus(true)
            imeOptions = imeOptions or EditorInfo.IME_ACTION_DONE
        }
        val form = context.dialogForm(listOf(input)).apply {
            // Align the editable text with the SESL title, accounting for the field's own inset.
            val inset = context.dp(24)
            setPaddingRelative((inset - input.paddingStart).coerceAtLeast(0), paddingTop,
                (inset - input.paddingEnd).coerceAtLeast(0), paddingBottom)
        }
        val box = AlertDialog.Builder(context)
            .setTitle(R.string.site_address)
            .setView(form)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_ok, null)
            .create()
        dialog = box
        box.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        box.show()
        val confirm = box.getButton(AlertDialog.BUTTON_POSITIVE)
        input.setOnEditorActionListener { _, action, _ ->
            action == EditorInfo.IME_ACTION_DONE && confirm.performClick()
        }
        input.requestFocus()
        confirm.setOnClickListener {
            val value = siteAddress(site, input.text.toString())
            if (value == null || sites.hosts.any { it.key != site && it.value.substringBefore('/') == value.substringBefore('/') })
                input.error = getString(R.string.site_invalid)
            else {
                changeHost(value)
                box.dismiss()
            }
        }
    }

    private fun test() {
        report(LookupStatus.Checking)
        val config = sites
        val source = site
        viewLifecycleOwner.lifecycleScope.launch {
            report(checkDeviceSource(source, config))
            if (status == LookupStatus.Verification && isResumed) requireActivity().verifySite(source) { test() }
        }
    }

    override fun onDestroyView() {
        dialog?.dismiss()
        dialog = null
        super.onDestroyView()
    }
}


// Use the installed Chromium version for both the interactive page and background requests.
@Volatile private var cachedAgent: String? = null
internal fun mobileAgent(context: Context): String? = cachedAgent ?: runCatching {
    android.webkit.WebSettings.getDefaultUserAgent(context)
        .replace("; wv)", ")").replace(" Version/4.0", "").also { cachedAgent = it }
}.getOrNull()

@android.annotation.SuppressLint("SetJavaScriptEnabled")
internal fun androidx.fragment.app.FragmentActivity.verifySite(
    site: DeviceSource, automatic: Boolean = true, retry: () -> Unit,
): Boolean {
    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
    val prefs = appearancePreferences()
    val sites = DeviceSites.read(this)
    val host = sites.hosts.getValue(site)
    if (automatic && (!prefs.getBoolean(site.key + "_prompt", true) ||
            prefs.getString(site.key + "_shown", null) == host)) return false
    val origin = sites.origin(site)
    val page = runCatching { WebView(this) }.getOrElse { return false }
    prefs.edit().putString(site.key + "_shown", host).apply()
    mobileAgent(this)?.let { page.settings.userAgentString = it }
    page.settings.apply {
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptEnabled = true
        domStorageEnabled = true
        setSupportMultipleWindows(true)
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(page, false)
    page.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            return uri.scheme != "https" || (request.isForMainFrame && uri.authority != Uri.parse(origin).authority)
        }
    }
    val box = AlertDialog.Builder(this).setTitle(host).setView(page)
        .setNegativeButton(R.string.ui_cancel, null)
        .setPositiveButton(R.string.site_retry) { _, _ ->
            // Persist permission for this origin only. CookieManager checks the actual
            // request path and expiry each time, including cookies scoped below "/".
            prefs.edit().putString(site.key + "_browser", origin).apply()
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    // flush() blocks on disk. A storage failure must not prevent an
                    // immediate lookup with the current in-memory browser session.
                    runCatching { CookieManager.getInstance().flush() }
                }
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    DeviceSites.read(this@verifySite).hosts[site] == host) retry()
            }
        }.show()
    val observer = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) { box.dismiss() }
    }
    lifecycle.addObserver(observer)
    box.setOnDismissListener {
        lifecycle.removeObserver(observer)
        page.stopLoading()
        (page.parent as? android.view.ViewGroup)?.removeView(page)
        page.destroy()
    }
    page.loadUrl(if (site == DeviceSource.MissAv) sites.missIndex else "$origin/")
    return true
}
