package com.snaix.pikpak.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.core.os.LocaleListCompat
import com.snaix.pikpak.drive.preview.PreviewCacheLimits
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.metatube.MetaTubeConfigStore
import com.snaix.pikpak.library.theporndb.ThePornDbConfigStore
import com.snaix.pikpak.library.tmdb.TmdbCatalog
import com.snaix.pikpak.player.PlaybackQuality
import com.snaix.pikpak.player.SubtitleMemory
import com.snaix.pikpak.player.SubtitleOptions
import com.snaix.pikpak.player.danmaku.AUTO_DANMAKU
import com.snaix.pikpak.player.danmaku.danmakuPreferences
import com.snaix.pikpak.settings.*
import com.snaix.pikpak.update.AUTO_APP_UPDATE_CHECK
import com.snaix.pikpak.workspace.DrawerQuotaPreferences
import org.json.JSONArray
import org.json.JSONObject

internal const val SETTINGS_SCOPE = "settings"
internal const val SOURCES_SCOPE = "sources"

private fun record(value: Any) = JSONObject().put("value", value)

// Never serialize whole preference stores. They also hold device identifiers, grants and runtime state.
private fun preferencesSection(
    name: String, prefs: SharedPreferences, defaults: Map<String, Any>,
    extra: (String) -> Any? = { null },
): PersonalSection {
    fun encode(value: Any) = record(if (value is Set<*>) JSONArray(value.filterIsInstance<String>().sorted()) else value)
    fun snapshot(): Map<String, JSONObject> {
        val all = prefs.all
        return buildMap {
            defaults.forEach { (key, fallback) -> put(key, encode(all[key] ?: fallback)) }
            for ((key, value) in all) if (value != null && extra(key) != null) put(key, encode(value))
        }
    }
    fun decode(key: String, json: JSONObject): Any {
        val value = json.get("value")
        return when (defaults[key] ?: extra(key)) {
            is Boolean -> value as Boolean
            is Int -> (value as Int).also { require(it >= 0 && (name != "schedule" || it < 1440)) }
            is String -> (value as String).also { require(it.length <= 1024) }
            is Set<*> -> (value as JSONArray).let { array ->
                require(array.length() <= 256)
                (0 until array.length()).map { (array.get(it) as String).also { v -> require(v.length <= 128) } }.toSet()
            }
            else -> error("Unknown preference")
        }
    }
    return PersonalSection(SETTINGS_SCOPE, name, ::snapshot, { key, row -> decode(key, row) }, { edits ->
        val before = snapshot()
        val edit = prefs.edit()
        for ((key, change) in edits) {
            if (!sameRecord(before[key], change.before)) continue
            when (val value = change.after?.let { decode(key, it) }) {
                null -> if (key in defaults || extra(key) != null) edit.remove(key)
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is String -> edit.putString(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        if (name == "schedule") edit.putString("revision", java.util.UUID.randomUUID().toString())
        check(edit.commit())
    })
}

internal fun providerSettings(context: Context): PersonalSection {
    val tmdb = TmdbCatalog(context)
    val meta = MetaTubeConfigStore(context)
    val porn = ThePornDbConfigStore(context)
    val prefs = context.appearancePreferences()
    val switches = mapOf<String, Pair<() -> Boolean, (Boolean) -> Unit>>(
        "tmdb" to ({ tmdb.applicationTokenEnabled } to tmdb::setApplicationTokenEnabled),
        "metatube" to ({ meta.enabled } to meta::setEnabled),
        "theporndb" to ({ porn.enabled } to porn::setEnabled),
        "remote" to ({ meta.remote } to meta::setRemote),
        "adult" to ({ prefs.getBoolean(ADULT_METADATA_ENABLED, false) } to { value: Boolean ->
            check(prefs.edit().putBoolean(ADULT_METADATA_ENABLED, value).commit())
        }),
    )
    return PersonalSection(SETTINGS_SCOPE, "providers",
        snapshot = { switches.mapValues { record(it.value.first()) } },
        validate = { key, row -> require(key in switches && row.get("value") is Boolean) },
        apply = { edits ->
            for ((key, change) in edits) {
                val (read, write) = switches[key] ?: continue
                if (sameRecord(record(read()), change.before)) change.after?.let { write(it.getBoolean("value")) }
            }
        })
}

private fun subtitleDefaults(context: Context): PersonalSection {
    val memory = SubtitleMemory(context)
    fun snapshot() = memory.defaults().copy(item = null, label = null, secondUri = null, secondName = null).toJson()
    return PersonalSection(SETTINGS_SCOPE, "subtitles", { mapOf("defaults" to snapshot()) },
        { key, row ->
            val options = SubtitleOptions.from(row)
            require(key == "defaults" && options.item == null && options.label == null &&
                options.secondUri == null && options.secondName == null && sameRecord(options.toJson(), row))
        }, { edits ->
            edits["defaults"]?.let { if (sameRecord(snapshot(), it.before)) memory.saveDefaults(
                it.after?.let(SubtitleOptions::from) ?: SubtitleOptions()) }
        })
}

internal fun settingsStores(context: Context, owner: String) = listOf(
    context.appearancePreferences(), context.danmakuPreferences(),
    context.getSharedPreferences("scheduled-backup-" + digestKey(owner), Context.MODE_PRIVATE),
    context.getSharedPreferences("auto-match-" + digestKey(owner), Context.MODE_PRIVATE),
    context.getSharedPreferences("playback-subtitles-" + digestKey("device-defaults"), Context.MODE_PRIVATE),
)

internal fun appSettingsSections(context: Context, owner: String): List<PersonalSection> {
    val (prefs, comments, scheduled, skip) = settingsStores(context, owner)
    return listOf(
        providerSettings(context),
        DeviceSettingsSync(context, owner).section(),
        preferencesSection("appearance", prefs, mapOf(
            APPEARANCE_THEME to ThemeMode.System.name, APPEARANCE_THUMBNAILS to true,
            APPEARANCE_SYSTEM_COLORS to true,
            APPEARANCE_STARTUP_PAGE to "Files", AUTO_APP_UPDATE_CHECK to true,
            DrawerQuotaPreferences.VISIBLE_KEY to DrawerQuotaPreferences.defaultVisible,
            DrawerQuotaPreferences.DENSITY_KEY to "Simple", "drawer_more_expanded" to false,
            "drawer_favorites_expanded" to true, DeveloperOptions.ENABLED to false,
            DeveloperOptions.SOURCE_INFO to false, DeveloperOptions.PLAYBACK_STATS to false,
        )) { if (it in setOf("drive_view", "drive_group", "drive_sort")) "" else if (it == "drive_descending") false else null },
        preferencesSection("library", prefs, mapOf(
            LIBRARY_NSFW_IN_WATCHING to false, LIBRARY_NSFW_EXPANDED_DEFAULT to false,
            TMDB_METADATA_LANGUAGE to "app", "library_excluded_categories" to emptySet<String>(),
        )),
        preferencesSection("matching", skip, emptyMap()) { if (personalLibraryFileId.matches(it)) false else null },
        preferencesSection("video", prefs, mapOf("video_processing_mode" to "Auto",
            PLAYBACK_DEFAULT_QUALITY to PlaybackQuality.Original.value,
            PLAYBACK_RATE_DISPLAY to RateDisplay.Automatic.name,
            "video_frame_multiplier" to 1, "video_sharpen" to false)) {
            if (it.startsWith("video_output.") && it.length <= 512) "" else null
        },
        subtitleDefaults(context),
        preferencesSection("danmaku", comments, mapOf(AUTO_DANMAKU to true, "scrolling" to true,
            "top" to true, "bottom" to true, "font_size" to 18, "opacity" to 100, "area" to 55, "scroll_seconds" to 6)),
        preferencesSection("cache", prefs, mapOf(DRIVE_FOLDER_STATS to true, APPEARANCE_PREVIEW_CACHE to false,
            PreviewCacheLimits.SIZE_KEY to 64, PreviewCacheLimits.COUNT_KEY to 480,
            PreviewCacheLimits.SIZE_ENABLED_KEY to true, PreviewCacheLimits.COUNT_ENABLED_KEY to true)),
        preferencesSection("schedule", scheduled, mapOf("wifi" to true, "charging" to true, "start" to 0, "end" to 0)),
        localeSection(context),
    )
}

private fun localeSection(context: Context): PersonalSection {
    fun snapshot() = record(AppLanguages.current(context).toLanguageTags())
    return PersonalSection(SETTINGS_SCOPE, "language", { mapOf("language" to snapshot()) },
        { key, row ->
            val tags = row.getString("value")
            require(key == "language" && tags.length <= 256 && LocaleListCompat.forLanguageTags(tags).toLanguageTags() == tags)
        }, { changes ->
            changes["language"]?.let { edit ->
                if (sameRecord(snapshot(), edit.before)) {
                    val locales = LocaleListCompat.forLanguageTags(edit.after?.getString("value").orEmpty())
                    AppLanguages.restore(context, locales)
                }
            }
        })
}

internal const val CONNECTIONS_SCOPE = "connections"

internal fun connectionSettings(context: Context): PersonalSection {
    val tmdb = TmdbCatalog(context)
    val meta = MetaTubeConfigStore(context)
    val porn = ThePornDbConfigStore(context)
    val service = context.getSharedPreferences("danmaku_service", Context.MODE_PRIVATE)
    fun snapshot() = buildMap {
        if (meta.hasServer) {
            val server = checkNotNull(meta.read())
            put("metatube", JSONObject().put("endpoint", server.endpoint.toString()).put("token", server.token))
        }
        if (!tmdb.hasApplicationToken) tmdb.token(includePaused = true)?.let { put("tmdb", record(it)) }
        if (porn.configured) put("theporndb", record(checkNotNull(porn.read())))
        service.getString("address", null)?.let { put("danmaku", record(it)) }
    }
    return PersonalSection(CONNECTIONS_SCOPE, "services", ::snapshot, { key, row ->
        when (key) {
            "metatube" -> parseServer(row)
            "tmdb" -> require(com.snaix.pikpak.library.tmdb.validTmdbToken(row.getString("value")))
            "theporndb" -> require(com.snaix.pikpak.library.theporndb.validThePornDbToken(row.getString("value")))
            "danmaku" -> com.snaix.pikpak.player.danmaku.DanDanPlay.compatible(row.getString("value"),
                com.snaix.pikpak.player.danmaku.DanmakuCache(context.cacheDir, null))
            else -> error("Unsupported service")
        }
    }, { edits ->
        val before = snapshot()
        for ((key, edit) in edits) {
            if (!sameRecord(before[key], edit.before)) continue
            val row = edit.after
            when (key) {
                "metatube" -> if (row == null) meta.clear() else meta.save(parseServer(row))
                "tmdb" -> if (!tmdb.hasApplicationToken) {
                    if (row == null) tmdb.clearCustomToken() else tmdb.save(row.getString("value"))
                }
                "theporndb" -> if (row == null) porn.clear() else porn.save(row.getString("value"))
                "danmaku" -> check(service.edit().putString("address", row?.getString("value")).commit())
            }
        }
    })
}

internal fun parseServer(row: JSONObject): com.snaix.pikpak.library.metatube.MetaTubeConnection {
    val token = row.optString("token").takeIf(String::isNotEmpty)
    require(token == null || com.snaix.pikpak.library.metatube.validMetaTubeToken(token))
    val url = requireNotNull(com.snaix.pikpak.library.metatube.metaTubeEndpoint(row.getString("endpoint")))
    return com.snaix.pikpak.library.metatube.MetaTubeConnection(url, token)
}
