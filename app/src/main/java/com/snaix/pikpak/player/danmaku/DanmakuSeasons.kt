package com.snaix.pikpak.player.danmaku

import android.content.Context
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.player.PlaybackWork
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.ScreenPart
import com.snaix.pikpak.workspace.parseScreenTitle
import org.json.JSONObject

internal data class DanmakuSeason(val title: String, val episodes: Map<String, Long>)

internal fun danmakuSlot(part: ScreenPart): String? {
    val episode = part.episode ?: return null
    return when (part.kind) {
        ScreenKind.Episode, ScreenKind.Special, ScreenKind.Ova, ScreenKind.Oad -> "${part.kind.name}:$episode"
        else -> null
    }
}

private val rawEpisode = Regex("""(?i)^\s*(?:EP(?:ISODE)?\s*)?(\d{1,3})(?=\s|[:：.、-]|$)""")

/** Only explicit remote numbers are bound. Duplicate labels stay available for manual selection. */
internal fun danmakuSeasons(matches: DanmakuMatches, season: Int): List<DanmakuSeason> =
    matches.episodes.filter { it.animeId > 0 }.groupBy(DanmakuEpisode::animeId).values.mapNotNull { rows ->
        val entries = rows.mapNotNull { row ->
            val hint = parseScreenTitle("Title ${row.episodeTitle}.mkv").part
                ?: rawEpisode.find(row.episodeTitle)?.groupValues?.get(1)?.toInt()?.let {
                    ScreenPart(ScreenKind.Episode, episode = it)
                }
            hint?.takeIf { it.season == null || it.season == season }?.let(::danmakuSlot)?.let { it to row.id }
        }.groupBy({ it.first }, { it.second }).mapNotNull { (slot, ids) ->
            ids.distinct().singleOrNull()?.let { slot to it }
        }.toMap()
        entries.takeIf { it.isNotEmpty() }?.let { DanmakuSeason(rows.first().seriesTitle, it) }
    }

internal class DanmakuSeasonMemory(context: Context, private val owner: String) {
    private val prefs = danmakuSeasonPrefs(context, owner)
    private fun key(service: String, work: PlaybackWork) =
        digestKey("season", service, work.storageKey, work.season?.toString().orEmpty())

    fun get(service: String, work: PlaybackWork): DanmakuSeason? {
        val season = prefs.getString(key(service, work), null) ?: return null
        return runCatching {
            val data = JSONObject(season)
            val episodes = data.getJSONObject("episodes")
            DanmakuSeason(data.getString("title"), episodes.keys().asSequence().associateWith(episodes::getLong))
        }.getOrNull()
    }

    fun set(service: String, work: PlaybackWork, season: DanmakuSeason?) {
        val id = key(service, work)
        synchronized(prefs) {
            val edit = prefs.edit()
            if (season == null) edit.remove(id)
            else edit.putString(id, JSONObject().put("title", season.title).put("episodes", JSONObject(season.episodes)).toString())
            edit.apply()
        }
        PersonalChanges.notify(owner, "playback/danmaku-seasons")
    }

    fun offset(service: String, fileId: String) = prefs.getInt(digestKey("offset", service, fileId), 0)

    fun setOffset(service: String, fileId: String, offset: Int) {
        val key = digestKey("offset", service, fileId)
        synchronized(prefs) {
            val edit = prefs.edit()
            if (offset == 0) edit.remove(key) else edit.putInt(key, offset)
            edit.apply()
        }
        PersonalChanges.notify(owner, "playback/danmaku-offsets")
    }
}
