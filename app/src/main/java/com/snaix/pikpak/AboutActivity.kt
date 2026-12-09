package com.snaix.pikpak

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.view.MenuProvider
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.oneuiproject.oneui.layout.ToolbarLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.temporal.WeekFields

class AboutActivity : MiniPlayerHostActivity() {
    private lateinit var glassPanel: AboutGlassPanel
    private val backdrop by lazy { AboutBackdropPhoto(applicationContext) }
    private var hasCustomBackground = false
    private var loadingBackground = false
    private val chooseBackground = registerForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) afterAppUnlock { updateBackground { backdrop.save(uri) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.workspace_about)
        findViewById<ToolbarLayout>(R.id.about_toolbar).apply {
            setTitle(getString(R.string.ui_about))
            showBackButton(onBackPressedDispatcher::onBackPressed)
        }
        addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                menu.add(Menu.NONE, R.id.about_background_action, Menu.NONE, R.string.about_background_title).apply {
                    icon = this@AboutActivity.icon(Symbol.Image, contentTextColors()?.defaultColor)
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    isEnabled = !loadingBackground
                    setOnMenuItemClickListener {
                        showBackgroundOptions()
                        true
                    }
                }
            }

            override fun onMenuItemSelected(menuItem: MenuItem) = false
        })
        val content = findViewById<View>(R.id.about_content)
        val scroll = findViewById<NestedScrollView>(R.id.about_scroll)
        scroll.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = minOf(right - left, dp(596))
            if (width > 0 && content.layoutParams.width != width) {
                content.layoutParams = content.layoutParams.apply { this.width = width }
            }
        }
        glassPanel = findViewById(R.id.about_glass_panel)
        glassPanel.bindArtwork(findViewById(R.id.about_artwork), findViewById(R.id.about_glass_mark))
        findViewById<View>(R.id.about_details).background = themedCardBackground()
        scroll.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, y, _, _ ->
            glassPanel.onScrollOffsetChanged(y)
        })
        updateBackground { backdrop.load() }
        findViewById<ImageView>(R.id.about_author_avatar).apply {
            setImageDrawable(RoundedBitmapDrawableFactory.create(resources,
                BitmapFactory.decodeResource(resources, R.drawable.about_author)).apply {
                isCircular = true
                isFilterBitmap = true
            })
        }

        val version = installedAppVersion()
        val versionLabel = getString(R.string.about_version, version.name, version.build)
        var versionTaps = 0
        var lastVersionTap = 0L
        findViewById<Button>(R.id.about_version).apply {
            text = versionLabel
            contentDescription = getString(R.string.about_copy_version, versionLabel)
            contentTextColors(secondary = true)?.let(::setTextColor)
            val copy = context.icon(Symbol.Copy, currentTextColor)?.apply { setBounds(0, 0, dp(16), dp(16)) }
            setCompoundDrawablesRelative(null, null, copy, null)
            setOnClickListener {
                if (!DeveloperOptions.isEnabled(context)) {
                    val now = SystemClock.uptimeMillis()
                    versionTaps = if (now - lastVersionTap > DeveloperOptions.TAP_TIMEOUT_MS) 1 else versionTaps + 1
                    lastVersionTap = now
                    if (versionTaps == DeveloperOptions.UNLOCK_TAPS) {
                        context.appearancePreferences().edit().putBoolean(DeveloperOptions.ENABLED, true).apply()
                        versionTaps = 0
                        Toast.makeText(context, R.string.developer_options_unlocked, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (versionTaps > 1) return@setOnClickListener
                }
                val appName = getString(R.string.app_name)
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(appName, "$appName ${version.name} (${version.build})"))
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(
                    this@AboutActivity, getString(R.string.ui_copied_to_clipboard, versionLabel), Toast.LENGTH_SHORT,
                ).show()
            }
        }
        findViewById<Button>(R.id.about_github).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, context.icon(Symbol.External, currentTextColor), null)
            setOnClickListener { openGithub(DroidReleases.REPOSITORY_URL) }
        }
        findViewById<Button>(R.id.about_core).apply {
            text = getString(R.string.about_core_version, CoreRuntime.active.description)
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, context.icon(Symbol.ChevronEnd, currentTextColor), null)
            setOnClickListener { startActivity(Intent(this@AboutActivity, CoreSettingsActivity::class.java)) }
        }
        findViewById<Button>(R.id.about_design).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, context.icon(Symbol.Info, currentTextColor), null)
            setOnClickListener {
                AlertDialog.Builder(this@AboutActivity)
                    .setTitle(R.string.about_design_title)
                    .setMessage(R.string.about_design_description)
                    .setPositiveButton(R.string.ui_ok, null)
                    .show()
            }
        }
        val status = findViewById<TextView>(R.id.about_update_status)
        contentTextColors(secondary = true)?.let(status::setTextColor)
        findViewById<Button>(R.id.about_check_updates).apply {
            val accent = context.accentColor()
            val onAccent = if (ColorUtils.calculateContrast(Color.BLACK, accent) >=
                ColorUtils.calculateContrast(Color.WHITE, accent)) Color.BLACK else Color.WHITE
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
            val subdued = ColorUtils.blendARGB(context.raisedSurfaceColor(), accent, .18f)
            val fill = GradientDrawable().apply {
                cornerRadius = dp(15).toFloat()
                color = ColorStateList(states, intArrayOf(subdued, accent))
            }
            background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(onAccent, 35)), fill, null)
            setTextColor(ColorStateList(states, intArrayOf(context.contentTextColors(true)?.defaultColor ?: onAccent, onAccent)))
            setOnClickListener { checkUpdate(this, status, version) }
        }
        setupDriveActivity()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        if (::glassPanel.isInitialized) glassPanel.observeTouch(event)
        return handled
    }

    private fun showBackgroundOptions() {
        AlertDialog.Builder(this)
            .setTitle(R.string.about_background_title)
            .setMessage(R.string.about_background_description)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.about_background_choose) { _, _ ->
                chooseBackground.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            }
            .apply {
                if (hasCustomBackground) {
                    setNeutralButton(R.string.about_background_default) { _, _ ->
                        updateBackground {
                            backdrop.clear()
                            null
                        }
                    }
                }
            }
            .show()
    }

    private fun updateBackground(load: suspend () -> Bitmap?) {
        loadingBackground = true
        invalidateOptionsMenu()
        lifecycleScope.launch {
            try {
                val photo = withContext(Dispatchers.IO) { load() }
                hasCustomBackground = photo != null
                glassPanel.setPhoto(photo)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(this@AboutActivity, R.string.about_background_failed, Toast.LENGTH_SHORT).show()
            } finally {
                loadingBackground = false
                invalidateOptionsMenu()
            }
        }
    }

    private fun setupDriveActivity() {
        val card = findViewById<DriveActivityCard>(R.id.about_drive_activity)
        card.openDirectoryCache = {
            startActivity(settingsIntent(this, SettingsSection.Cache))
        }
        val model = (application as DroidApplication).activeCloudModel ?: return
        val firstDay = WeekFields.of(resources.configuration.locales[0]).firstDayOfWeek
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val warmupFinished = PreviewWarmupService.state.map { it.running }
                    .distinctUntilChanged().drop(1).filter { !it }.map { Unit }
                val directoryChanges = merge(PreviewWarmupService.indexCommits, warmupFinished).onStart { emit(Unit) }
                combine(
                    model.observe { model.driveActivityOwner() },
                    DriveSearchCache.cleared,
                    directoryChanges,
                ) { owner, _, _ -> owner }.collectLatest { owner ->
                    if (owner == null) {
                        card.showMessage(R.string.about_activity_sign_in)
                    } else {
                        card.showMessage(R.string.about_activity_loading)
                        val data = try {
                            model.readDriveActivity(firstDay, ZoneId.systemDefault())
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            null
                        }
                        if (data != null) card.showActivity(data)
                        else card.showMessage(R.string.about_activity_cache_missing, showCache = true)
                    }
                }
            }
        }
    }

    private fun checkUpdate(button: Button, status: TextView, version: InstalledAppVersion) {
        button.isEnabled = false
        button.setText(R.string.app_update_checking)
        status.visibility = View.GONE
        lifecycleScope.launch {
            try {
                val release = (application as DroidApplication).appUpdateChecks.manual()
                val newer = release.isNewerThan(version.name)
                val current = version.name.removeSuffix("-test") == release.version
                status.text = getString(
                    if (current) R.string.app_update_current else R.string.app_update_latest, release.version,
                )
                if (newer && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    !isFinishing && !isInPictureInPictureMode
                ) showDroidUpdate(release)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                status.setText(R.string.app_update_check_failed)
            } finally {
                status.visibility = View.VISIBLE
                button.setText(R.string.app_update_check)
                button.isEnabled = true
            }
        }
    }
}

internal fun AppCompatActivity.showDroidUpdate(release: DroidRelease) {
    if (appPrivacy?.state?.value?.locked == true) return
    if (packageName == DROID_RELEASE_PACKAGE) {
        val fragments = supportFragmentManager
        if (!fragments.isStateSaved && fragments.findFragmentByTag(DroidUpdateDialog.TAG) == null) {
            DroidUpdateDialog.forRelease(release).show(fragments, DroidUpdateDialog.TAG)
        }
    } else {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.app_update_available, release.version))
            .setMessage(R.string.app_update_test_description)
            .setNegativeButton(R.string.ui_cancel, null)
            .setPositiveButton(R.string.app_update_view_release) { _, _ -> openGithub(release.page) }
            .show()
    }
}

private fun AppCompatActivity.openGithub(url: String) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.about_open_link_failed, Toast.LENGTH_SHORT).show()
    }
}
