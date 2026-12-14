package com.snaix.pikpak.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.R
import com.snaix.pikpak.SettingsActivity
import com.snaix.pikpak.applySummaryColors
import com.snaix.pikpak.library.metadata.LookupStatus
import com.snaix.pikpak.library.metadata.checkDeviceSource
import com.snaix.pikpak.library.metatube.SourceTest
import com.snaix.pikpak.library.metatube.DeviceSource
import com.snaix.pikpak.library.metatube.MetaTubeConfigStore
import com.snaix.pikpak.library.metatube.SourceCatalog
import com.snaix.pikpak.library.metatube.equivalentJson
import com.snaix.pikpak.library.metatube.publicRuleHost
import com.snaix.pikpak.ui.dialogForm
import com.snaix.pikpak.ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Intent.deviceSource(context: Context): DeviceSource? =
    SourceCatalog.entries(context).firstOrNull { it.name.equals(getStringExtra("site"), ignoreCase = it.builtin) }

private val packagedHosts by lazy {
    listOf(DeviceSource.Jav321, DeviceSource.JavBus, DeviceSource.MissAv).associateWith { it.defaultHost }
}
internal fun siteAddress(site: DeviceSource, input: String): String? {
    val value = input.trim().removePrefix("https://").trimEnd('/')
    val hostname = value.substringBefore('/').lowercase()
    if (!publicRuleHost(hostname)) return null
    val path = value.substringAfter('/', "")
    return when {
        path.isEmpty() -> hostname
        path == site.defaultHost.substringAfter('/', "") -> "$hostname/$path"
        site == DeviceSource.MissAv && path.matches(Regex("(?:dm[0-9]{1,8}/)?ja")) -> "$hostname/$path"
        else -> null
    }
}

internal data class DeviceSites(
    val hosts: Map<DeviceSource, String> = packagedHosts,
    val app: Context? = null,
    private val trustedMirrors: Map<DeviceSource, String> = emptyMap(),
    private val accountPrefs: SharedPreferences? = null,
) {
    fun trustedOrigin(source: DeviceSource): Boolean {
        if (app != null && accountPrefs != null && SourceCatalog.preferences(app) !== accountPrefs) return false
        val active = hosts.keys.firstOrNull { it == source } ?: return false
        val host = hosts.getValue(active)
        return active.trustedBuiltin && source.trustedBuiltin &&
            (host.substringBefore('/') == packagedHosts[active]?.substringBefore('/') || trustedMirrors[active] == host)
    }

    fun origin(source: DeviceSource) = "https://${(hosts[source] ?: source.defaultHost).substringBefore('/')}"
    val missIndex get() = "https://" + hosts.getValue(DeviceSource.MissAv).let { if ('/' in it) it else "$it/ja" }

    // Re-arm the one-shot prompt only after parsing a fresh, usable result.
    // A dismissed or unsuccessful verification must never cause a retry loop.
    fun lookupSucceeded(site: DeviceSource) {
        if (!trustedOrigin(site)) return
        val prefs = accountPrefs ?: return
        val key = site.key + "_shown"
        if (prefs.getString(key, null) == hosts.getValue(site)) prefs.edit().remove(key).apply()
    }

    companion object {
        fun read(context: Context): DeviceSites {
            val prefs = SourceCatalog.preferences(context)
            val sources = SourceCatalog.entries(context)
            val hosts = sources.associateWith { site ->
                siteAddress(site, prefs.getString(site.key + "_host", null).orEmpty()) ?: site.defaultHost
            }
            val trusted = sources.mapNotNull { site ->
                prefs.getString(site.key + "_trustedHost", null)?.let { site to it }
            }.toMap()
            return DeviceSites(hosts, context.applicationContext, trusted, prefs)
        }
    }
}

// WebView owns expiry. Never copy the cookie jar, site logins or gateway token.
internal fun clearanceCookie(address: String): String? = runCatching {
    CookieManager.getInstance().getCookie(address)?.split(';')?.map(String::trim)
        ?.firstOrNull { it.startsWith("cf_clearance=") && it.length > 13 }
}.getOrNull()

internal data class SourceHealth(val status: LookupStatus, val elapsedMillis: Long? = null) {
    fun text(context: Context): String = elapsedMillis?.let {
        context.getString(R.string.metadata_source_timed_result, context.getString(status.label), it)
    } ?: context.getString(status.label)
}

internal suspend fun measureDeviceSource(site: DeviceSource, config: DeviceSites): SourceHealth {
    val started = SystemClock.elapsedRealtime()
    val status = checkDeviceSource(site, config)
    return SourceHealth(status, SystemClock.elapsedRealtime() - started)
}

class DeviceSiteFragment : PreferenceFragmentCompat() {
    private lateinit var site: DeviceSource
    private val model get() = (requireActivity().application as DroidApplication).cloudModel
    private val accountOwner get() = model.accountSession()?.account?.dataScope
    private val prefs by lazy { SourceCatalog.preferences(requireContext()) }
    private val sites get() = DeviceSites.read(requireContext())
    private val host get() = sites.hosts[site] ?: site.defaultHost
    private var dialog: AlertDialog? = null
    private var health: SourceHealth? = null
    private var testing: Job? = null
    private var deleting = false
    private var exportOwner: String? = null
    private val exporter = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val owner = exportOwner
        exportOwner = null
        if (uri != null && owner != null && owner == accountOwner) {
            val app = requireContext().applicationContext
            val raw = if (site.builtin) {
                SourceCatalog.localBuiltin(app, owner)[site.id]?.let { SourceCatalog.effectiveRule(site.id, it) }
                    ?: SourceCatalog.bundled(app).getValue(site.id)
            } else SourceCatalog.localCustom(app, owner)[site.id] ?: return@registerForActivityResult
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { it.write(raw.toByteArray()) }
                    }
                    Toast.makeText(app, R.string.ui_done, Toast.LENGTH_SHORT).show()
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { Toast.makeText(app, R.string.model_action_failed, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun confirmReset() {
        val session = model.accountSession() ?: return
        val source = site
        dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.rule_reset)
            .setMessage(getString(R.string.rule_reset_confirm, source.label))
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.rule_reset) { _, _ ->
                if (!model.isCurrentAccount(session)) return@setPositiveButton
                viewLifecycleOwner.lifecycleScope.launch {
                    deleting = true
                    render()
                    try {
                        model.accountDataSync.restoreBuiltin(session, source.id)
                        if (model.isCurrentAccount(session)) {
                            changeHost(SourceCatalog.original(source.id).defaultHost)
                            Toast.makeText(requireContext(), R.string.ui_done, Toast.LENGTH_SHORT).show()
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { Toast.makeText(requireContext(), R.string.metadata_source_sync_failed, Toast.LENGTH_LONG).show() }
                    finally { deleting = false; if (view != null) render() }
                }
            }.show()
    }

    private var displayedHost: String? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
        val initial = requireActivity().intent.deviceSource(requireContext())
        val openedOwner = requireActivity().intent.getStringExtra("sourceOwner")
        if (initial == null || (openedOwner != null && accountOwner != openedOwner)) {
            requireActivity().finish()
            return
        }
        site = initial
        exportOwner = savedInstanceState?.getString("exportOwner")
        val intent = requireActivity().intent
        val status = savedInstanceState?.getString("health") ?: if (savedInstanceState == null) intent.getStringExtra("status") else null
        val elapsed = savedInstanceState?.getLong("elapsed", -1) ?: intent.getLongExtra("elapsed", -1)
        health = LookupStatus.entries.firstOrNull { it.name == status && it != LookupStatus.Checking }?.let {
            SourceHealth(it, elapsed.takeIf { ms -> ms >= 0L })
        }
        buildRows()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("exportOwner", exportOwner)
        outState.putString("health", health?.status?.name)
        outState.putLong("elapsed", health?.elapsedMillis ?: -1L)
    }

    private fun editTest() {
        val owner = accountOwner ?: return
        val source = site
        val app = requireContext().applicationContext
        dialog = requireContext().testEditor(source.test, if (source.builtin) SourceCatalog.original(source.id).test else null) { test ->
            if (test == source.test || owner != accountOwner) return@testEditor
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { SourceCatalog.saveTest(app, owner, source, test) }
                    if (accountOwner == owner && view != null) report(null)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { Toast.makeText(app, R.string.model_action_failed, Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun buildRows() {
        preferenceScreen.apply {
            removeAll()
            metadataAction("address", R.string.site_address) { editHost() }
            metadataAction("reset", R.string.site_reset) { changeHost(site.defaultHost) }
            metadataAction("test", R.string.test_lookup) { test() }
            metadataAction("sample", R.string.test_sample, ::editTest)
            if (site.trustedBuiltin) {
                addPreference(SwitchPreferenceCompat(context).apply {
                    key = site.key + "_prompt"
                    isPersistent = false
                    isIconSpaceReserved = false
                    setTitle(R.string.site_prompt)
                    setSummary(R.string.site_prompt_help)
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
            }
            metadataAction("rule_info", R.string.rule_details) {
                val time = accountOwner?.let { SourceCatalog.changedAt(context, it, site.id) }
                val info = getString(R.string.rule_info, site.rule.getInt("schemaVersion"),
                    time?.let { java.text.DateFormat.getDateTimeInstance(3, 3).format(java.util.Date(it)) } ?: site.id)
                dialog = AlertDialog.Builder(context).setTitle(site.label).setMessage(info)
                    .setPositiveButton(R.string.ui_ok, null).show()
            }
            if (site.builtin) metadataAction("rule_reset", R.string.rule_reset, ::confirmReset)
            metadataAction("export", R.string.rule_export) {
                exportOwner = accountOwner
                if (exportOwner != null) exporter.launch(site.id + ".json")
            }
            if (!site.builtin) {
                metadataAction("share", R.string.rule_share) {
                    val owner = accountOwner ?: return@metadataAction
                    val raw = SourceCatalog.localCustom(context, owner)[site.id] ?: return@metadataAction
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, raw).putExtra(Intent.EXTRA_TITLE, site.id + ".json"), getString(R.string.rule_share)))
                }
                metadataAction("delete", R.string.metadata_source_delete, ::confirmDelete)
            }
            applySummaryColors()
        }
        render()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (!::site.isInitialized) return
        // Capture the preference file for the account that opened this screen.
        val openedPrefs = prefs
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                SourceCatalog.changes.collect {
                    val current = requireActivity().intent.deviceSource(requireContext())
                    if (current == null || SourceCatalog.preferences(requireContext()) !== openedPrefs) {
                        requireActivity().finish()
                    } else if (!equivalentJson(site.rule, current.rule) || displayedHost != host) {
                        testing?.cancel()
                        dialog?.dismiss()
                        site = current
                        health = null
                        requireActivity().setResult(Activity.RESULT_OK, Intent().putExtra("site", site.name).putExtra("sourceOwner", accountOwner))
                        buildRows()
                        (requireActivity() as SettingsActivity).updateTitle()
                    } else render()
                }
            }
        }
    }

    private fun render() {
        val config = sites
        preferenceScreen.isEnabled = health?.status != LookupStatus.Checking && !deleting
        displayedHost = config.hosts[site] ?: site.defaultHost
        findPreference<Preference>("address")!!.summary = displayedHost
        findPreference<Preference>("reset")!!.isVisible = host != site.defaultHost
        val enabled = !site.builtin || MetaTubeConfigStore(requireContext()).let { it.device && site in it.sources }
        findPreference<Preference>("test")!!.apply {
            isEnabled = enabled && site.test != null
            summary = health?.text(requireContext())
        }
        findPreference<Preference>("sample")!!.apply {
            isEnabled = accountOwner != null
            summary = site.test?.query ?: getString(R.string.test_unset)
        }
        val trusted = config.trustedOrigin(site)
        findPreference<SwitchPreferenceCompat>(site.key + "_prompt")?.apply {
            isVisible = trusted
            isChecked = prefs.getBoolean(key, true)
        }
        findPreference<Preference>("verify")?.apply {
            isVisible = trusted
            isEnabled = enabled
        }
        findPreference<Preference>("forget")?.isVisible = trusted && prefs.contains(site.key + "_browser")
    }

    private fun report(value: SourceHealth?) {
        health = value
        requireActivity().setResult(Activity.RESULT_OK, Intent().putExtra("site", site.name).putExtra("sourceOwner", accountOwner)
            .putExtra("status", value?.status?.takeUnless { it == LookupStatus.Checking }?.name)
            .putExtra("elapsed", value?.elapsedMillis ?: -1L))
        render()
    }

    private fun changed() {
        MetaTubeConfigStore.invalidateMetadata()
        report(null)
    }

    private fun changeHost(value: String) {
        if (value == host && (!site.trustedBuiltin || sites.trustedOrigin(site))) return
        val edit = prefs.edit().remove(site.key + "_browser").remove(site.key + "_shown")
        if (value == site.defaultHost) edit.remove(site.key + "_host") else edit.putString(site.key + "_host", value)
        if (site.trustedBuiltin) edit.putString(site.key + "_trustedHost", value)
        edit.apply()
        changed()
    }

    private fun confirmDelete() {
        val context = requireContext()
        val owner = accountOwner ?: return
        val source = site
        dialog = AlertDialog.Builder(context).setTitle(R.string.metadata_source_delete)
            .setMessage(getString(R.string.metadata_source_delete_confirm, site.label))
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.ui_delete) { _, _ ->
                deleting = true
                render()
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            SourceCatalog.remove(context, source, owner)
                        }
                        if (accountOwner == owner) {
                            Toast.makeText(context, R.string.ui_deleted, Toast.LENGTH_SHORT).show()
                        }
                        requireActivity().finish()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        deleting = false
                        render()
                        if (accountOwner == owner) Toast.makeText(context, R.string.metadata_source_delete_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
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
            if (value == null || (site.trustedBuiltin && sites.hosts.any {
                    it.key != site && it.key.trustedBuiltin && it.value.substringBefore('/') == value.substringBefore('/')
                }))
                input.error = getString(R.string.site_invalid)
            else {
                changeHost(value)
                box.dismiss()
            }
        }
    }

    private fun test() {
        if (site.test == null) return
        report(SourceHealth(LookupStatus.Checking))
        val config = sites
        val source = site
        testing = viewLifecycleOwner.lifecycleScope.launch {
            val result = measureDeviceSource(source, config)
            if (config != sites) {
                report(null)
                return@launch
            }
            report(result)
            if (result.status == LookupStatus.Verification && isResumed) requireActivity().verifySite(source) { test() }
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
    val prefs = SourceCatalog.preferences(this)
    val sites = DeviceSites.read(this)
    if (!sites.trustedOrigin(site)) return false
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
            val current = DeviceSites.read(this)
            if (SourceCatalog.preferences(this) !== prefs || !current.trustedOrigin(site) ||
                current.hosts[site] != host) return@setPositiveButton
            prefs.edit().putString(site.key + "_browser", origin).apply()
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    // flush() blocks on disk. A storage failure must not prevent an
                    // immediate lookup with the current in-memory browser session.
                    runCatching { CookieManager.getInstance().flush() }
                }
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    SourceCatalog.preferences(this@verifySite) === prefs &&
                    DeviceSites.read(this@verifySite).let { it.trustedOrigin(site) && it.hosts[site] == host }) retry()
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
