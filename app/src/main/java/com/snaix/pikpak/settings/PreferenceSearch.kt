package com.snaix.pikpak.settings

import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.widget.doAfterTextChanged
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.recyclerview.widget.LinearLayoutManager
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.library.metatube.SourceCatalog
import com.snaix.pikpak.ui.label
import dev.oneuiproject.oneui.layout.ToolbarLayout
import com.snaix.pikpak.R
import com.snaix.pikpak.SettingsSection
import com.snaix.pikpak.settingsIntent
import com.snaix.pikpak.ui.dp

private data class SearchTarget(val title: String, val section: SettingsSection?, val key: String?, val keywords: String, val site: String? = null)

internal fun PreferenceFragmentCompat.searchPreferences() {
    val ctx = requireContext()
    val targets = mutableListOf<SearchTarget>()
    fun add(group: PreferenceGroup) {
        for (i in 0 until group.preferenceCount) {
            val item = group.getPreference(i)
            if (!item.isVisible) continue
            if (item is PreferenceGroup) add(item)
            else if (item.key != null) targets.add(SearchTarget(item.title.toString(),
                SettingsSection.entries.firstOrNull { it.name == item.key }, item.key, item.summary?.toString().orEmpty()))
        }
    }
    add(preferenceScreen)
    val app = ctx.applicationContext as DroidApplication
    val account = app.cloudModel.accountSession()
    fun link(title: Int, section: SettingsSection, key: String? = null, aliases: String = "") {
        targets.add(SearchTarget(getString(title), section, key, getString(section.title) + " " + aliases))
    }
    val playback = SettingsSection.Playback
    link(R.string.playback_default_quality, playback, PLAYBACK_DEFAULT_QUALITY,
        "原画 原畫 清晰度 分辨率 解析度 片源 4K 2160p 1440p 1080p 720p 480p 360p resolution source quality")
    link(R.string.video_processing_title, playback, "player_video_processing", getString(R.string.search_video))
    link(R.string.playback_rate_title, playback, PLAYBACK_RATE_DISPLAY, "网速 網速 下载速度 下載速度 network speed")
    link(R.string.danmaku_auto, playback, com.snaix.pikpak.player.danmaku.AUTO_DANMAKU, "弹幕 彈幕")
    link(R.string.danmaku_appearance, playback, "danmaku_appearance", "弹幕 彈幕")
    link(R.string.subtitle_settings, playback, "subtitle_defaults")
    link(R.string.workspace_settings_startup_page, SettingsSection.Navigation, APPEARANCE_STARTUP_PAGE, "首页 首頁 startup")
    link(R.string.drawer_quota_selection, SettingsSection.Navigation, com.snaix.pikpak.workspace.DrawerQuotaPreferences.VISIBLE_KEY)
    link(R.string.drawer_quota_density, SettingsSection.Navigation, com.snaix.pikpak.workspace.DrawerQuotaPreferences.DENSITY_KEY)
    link(R.string.app_language_title, SettingsSection.Display, "app_language")
    link(R.string.settings_light_dark, SettingsSection.Display, APPEARANCE_THEME,
        getString(R.string.workspace_settings_appearance) + " 主题 主題 theme dark light")
    if (android.os.Build.VERSION.SDK_INT >= 31) link(
        if (ctx.hasOneUiPalette()) R.string.settings_one_ui_palette else R.string.settings_system_colors,
        SettingsSection.Display, APPEARANCE_SYSTEM_COLORS,
        getString(R.string.settings_palette_system) + " 动态色 動態色 调色板 調色盤 dynamic color palette")
    link(R.string.workspace_settings_thumbnails, SettingsSection.Navigation, APPEARANCE_THUMBNAILS, getString(R.string.workspace_settings_thumbnails_description))
    link(R.string.widget_add, SettingsSection.SystemIntegration, "pin_continue_watching_widget", "widget 小组件 小工具")
    link(R.string.settings_system_integration, SettingsSection.SystemIntegration, "drive_documents")
    link(R.string.library_nsfw_in_watching, SettingsSection.Library, LIBRARY_NSFW_IN_WATCHING)
    link(R.string.library_nsfw_expanded_default, SettingsSection.Library, LIBRARY_NSFW_EXPANDED_DEFAULT)
    link(R.string.metadata_adult_enabled, SettingsSection.Library, ADULT_METADATA_ENABLED, "影音库 影音庫 刮削 " + getString(R.string.metadata_settings))
    link(R.string.metadata_tmdb, SettingsSection.MetadataTmdb)
    link(R.string.metadata_theporndb, SettingsSection.MetadataThePornDb)
    link(R.string.library_metadata_folders, SettingsSection.LibraryFolders)
    val meta = SettingsSection.MetadataMetaTube
    link(R.string.metadata_metatube, meta, aliases = getString(R.string.search_source) + " MetaTrip MetaTribe")
    link(R.string.local_sites, SettingsSection.MetadataSites)
    link(R.string.native_movies, SettingsSection.MetadataSites, "metadata_native_sources",
        "MetaTube Go " + com.snaix.pikpak.library.metatube.NativeMetaTube.hosts.keys.joinToString(" "))
    link(R.string.native_actors, SettingsSection.MetadataSites, "metadata_native_actors", "Gfriends")
    link(R.string.metadata_source_import, SettingsSection.MetadataSites, "metadata_source_import", "JSON")
    link(R.string.metadata_parallel_sites, meta, "metadata_parallel_sites")
    link(R.string.metadata_metatube_concurrency, meta, "metatube_library_concurrency")
    link(R.string.test_enabled, SettingsSection.MetadataSites, "metadata_local_test")
    for (source in SourceCatalog.entries(ctx)) {
        targets.add(SearchTarget(source.label, SettingsSection.MetadataSite, null,
            source.id + " " + source.defaultHost + " " + getString(R.string.test_sample), source.id))
    }
    link(R.string.clear_backups, SettingsSection.Sync, "clear_backups")
    link(R.string.sync_password, SettingsSection.Sync, "sync_password", "加密 encryption")
    link(R.string.auto_personal, SettingsSection.Sync, "personal_auto")
    link(R.string.sync_scope, SettingsSection.Sync, "personal_options", getString(R.string.sync_options) + " MetaTube JSON token " + getString(R.string.sync_scope_titles))
    link(R.string.personal_sync_title, SettingsSection.Sync, "personal_now")
    link(R.string.sync_archive, SettingsSection.Sync, "personal_history")
    link(R.string.settings_cleanup, SettingsSection.Cleanup)
    link(R.string.match_retry, SettingsSection.Cache, "retry_unmatched")
    link(R.string.ui_cache_library_now, SettingsSection.Cache, "cache_library_now")
    link(R.string.workspace_settings_preview_cache, SettingsSection.Cache, APPEARANCE_PREVIEW_CACHE)
    link(R.string.workspace_settings_folder_stats, SettingsSection.Navigation, DRIVE_FOLDER_STATS, "索引 index")
    val query = AppCompatEditText(ctx).apply { setSingleLine(); setHint(R.string.preferences_search) }
    val rows = ArrayAdapter<String>(ctx, android.R.layout.simple_list_item_1)
    val list = ListView(ctx).apply { adapter = rows }
    val empty = ctx.label(size = 16f, secondary = true).apply {
        setText(R.string.search_none)
        gravity = android.view.Gravity.CENTER
    }
    val box = AlertDialog.Builder(ctx).setView(LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), 0)
        addView(query)
        addView(list, LinearLayout.LayoutParams(-1, ctx.dp(320)))
        addView(empty, LinearLayout.LayoutParams(-1, ctx.dp(96)))
        list.emptyView = empty
    }).setNegativeButton(R.string.ui_cancel, null).create()
    var results = targets.toList()
    fun refresh() {
        val term = query.text.toString().trim()
        results = targets.filter { it.title.contains(term, true) || it.keywords.contains(term, true) }
        rows.clear()
        rows.addAll(results.map {
            if (it.site != null) it.title + " · " + getString(R.string.metadata_metatube) else it.title
        })
    }
    query.doAfterTextChanged { refresh() }
    list.setOnItemClickListener { _, _, index, _ ->
        val result = results[index]
        box.dismiss()
        if (result.site != null && account != app.cloudModel.accountSession()) return@setOnItemClickListener
        if (result.key == APPEARANCE_SYSTEM_COLORS && ctx.hasOneUiPalette()) {
            AlertDialog.Builder(ctx).setTitle(R.string.settings_one_ui_palette)
                .setMessage(R.string.settings_one_ui_palette_hint).setPositiveButton(android.R.string.ok, null).show()
            return@setOnItemClickListener
        }
        if (result.section != null) startActivity(settingsIntent(ctx, result.section)
            .putExtra("focusPreference", result.key).putExtra("site", result.site)
            .putExtra("sourceOwner", account?.account?.dataScope))
        else result.key?.let { highlightPreference(it) }
    }
    refresh()
    box.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    box.show()
    query.requestFocus()
}

internal fun PreferenceFragmentCompat.highlightPreference(key: String) {
    val list = listView
    requireActivity().findViewById<ToolbarLayout>(R.id.workspace_settings_toolbar).setExpanded(false, false)
    list.post {
        if (!isAdded || view == null) return@post
        val callback = list.adapter as? PreferenceGroup.PreferencePositionCallback ?: return@post
        val position = callback.getPreferenceAdapterPosition(key)
        if (position < 0) return@post
        (list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, 0)
        list.postDelayed({
            list.findViewHolderForAdapterPosition(position)?.itemView?.let { row ->
                row.isPressed = true
                row.postDelayed({ row.isPressed = false }, 440L)
            }
        }, 180L)
    }
}
