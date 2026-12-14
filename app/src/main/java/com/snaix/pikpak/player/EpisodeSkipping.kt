package com.snaix.pikpak.player

import android.content.Context
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.ScreenBinding
import com.snaix.pikpak.library.ScreenMedia
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.parseScreenTitle
import org.json.JSONObject

internal data class PlaybackWork(val binding: ScreenBinding) {
    val season get() = binding.part.season
    val episode get() = binding.part.episode
    val kind get() = binding.part.kind
    val storageKey get() = binding.key.work.let { digestKey(it.title, it.year?.toString().orEmpty(), it.partition) }
}

internal fun playbackWork(file: CloudFile, override: ScreenBinding?): PlaybackWork? {
    val media = ScreenMedia(file, parseScreenTitle(file.name), override)
    return media.binding?.takeIf {
        it.part.kind in setOf(ScreenKind.Episode, ScreenKind.Special, ScreenKind.Ova, ScreenKind.Oad)
    }?.let(::PlaybackWork)
}

internal data class SkipInterval(val start: Long, val end: Long) {
    init { require(start >= 0 && end > start) }
    operator fun contains(position: Long) = position >= start && position < end
}

internal data class EpisodeSkipRules(val intro: SkipInterval? = null, val outro: SkipInterval? = null) {
    init { require(intro == null || outro == null || intro.end <= outro.start) }
    val intervals get() = listOfNotNull(intro, outro)
}

internal class EpisodeSkips(private val context: Context) {
    private fun name(owner: String) = "episode-skips-${digestKey(owner)}"
    fun prefs(owner: String) = context.getSharedPreferences(name(owner), Context.MODE_PRIVATE)

    fun read(owner: String, work: PlaybackWork): EpisodeSkipRules = prefs(owner).getString(work.storageKey, null)?.let {
        runCatching {
            val content = JSONObject(it)
            fun read(key: String) = content.optJSONObject(key)?.let { value ->
                SkipInterval(value.getLong("start"), value.getLong("end"))
            }
            EpisodeSkipRules(read("intro"), read("outro"))
        }.getOrNull()
    } ?: EpisodeSkipRules()

    fun save(owner: String, work: PlaybackWork, rules: EpisodeSkipRules) {
        fun value(interval: SkipInterval?) = interval?.let { JSONObject().put("start", it.start).put("end", it.end) }
        val prefs = prefs(owner)
        synchronized(prefs) {
            val edit = prefs.edit()
            if (rules.intervals.isEmpty()) edit.remove(work.storageKey)
            else edit.putString(work.storageKey, JSONObject().put("intro", value(rules.intro)).put("outro", value(rules.outro)).toString())
            edit.apply()
        }
        PersonalChanges.notify(owner, "playback/skips")
    }

    fun forget(owner: String) = prefs(owner).let { synchronized(it) { it.edit().clear().commit() } }
}

/** Decisions belong to an episode, so reloading a source or seeking back cannot re-arm a skip. */
internal class EpisodeSkipState {
    private val used = mutableSetOf<SkipInterval>()
    var cancelled = false
        private set

    fun skip(position: Long, duration: Long, rules: EpisodeSkipRules): SkipInterval? {
        if (cancelled || duration < 60_000) return null
        val range = rules.intervals.firstOrNull {
            position in it && it.end <= duration && it.end - it.start < duration / 2 && it !in used
        } ?: return null
        used += range
        return range
    }

    fun userSeek(from: Long, to: Long, rules: EpisodeSkipRules) {
        used.addAll(rules.intervals.filter { to in it || to < from && to <= it.start && from >= it.start })
    }

    fun save(out: android.os.Bundle) {
        out.putBoolean("skipCancelled", cancelled)
        out.putLongArray("skipUsed", used.flatMap { listOf(it.start, it.end) }.toLongArray())
    }

    fun restore(from: android.os.Bundle?, rules: EpisodeSkipRules) {
        if (from == null) return
        val recorded = from.getLongArray("skipUsed")?.toList()?.chunked(2).orEmpty()
        used.addAll(rules.intervals.filter { listOf(it.start, it.end) in recorded })
        cancelled = from.getBoolean("skipCancelled")
    }

    fun cancel() { cancelled = true }
    fun reset() { cancelled = false; used.clear() }
}
