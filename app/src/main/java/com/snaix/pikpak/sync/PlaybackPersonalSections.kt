package com.snaix.pikpak.sync

import android.content.Context
import android.content.SharedPreferences
import com.snaix.pikpak.player.EpisodeSkips
import com.snaix.pikpak.player.PlaybackMarkStore
import com.snaix.pikpak.player.danmaku.danmakuSeasonPrefs
import org.json.JSONObject

private val hashKey = Regex("[a-zA-Z0-9_-]{43}")
private val episodeSlot = Regex("(Episode|Special|Ova|Oad):[0-9]{1,4}")
private val addressInTitle = Regex("""(?i)(?:[a-z][a-z0-9+.-]*://|\b(?:file|content|data):)""")

internal fun playbackPersonalSections(context: Context, owner: String): List<PersonalSection> {
    val marks = PlaybackMarkStore(context)
    val danmaku = danmakuSeasonPrefs(context, owner)
    return listOf(
        playbackSection("marks", marks.prefs(owner), ::validateMarks, prefix = PlaybackMarkStore.CLOUD,
            prepare = { marks.recognizeKnownFiles(owner) },
            recoverKeys = { claims, previouslySynced -> marks.recoverClaimedHashes(owner, claims, previouslySynced) }),
        playbackSection("skips", EpisodeSkips(context).prefs(owner), ::validateSkips),
        playbackSection("danmaku-seasons", danmaku, ::validateSeason, record = { raw ->
            (raw as? String)?.let { text ->
                val row = JSONObject(text)
                val title = row.getString("title").takeUnless(addressInTitle::containsMatchIn).orEmpty()
                JSONObject().put("title", title).put("episodes", row.getJSONObject("episodes"))
            }
        }),
        playbackSection("danmaku-offsets", danmaku, { row ->
            require(row.length() == 1 && integer(row.get("milliseconds")) in -60_000L..60_000L)
        }, record = { raw -> (raw as? Int)?.let { JSONObject().put("milliseconds", it) } },
            write = { id, row -> putInt(id, row.getInt("milliseconds")) }),
    )
}

/** The player uses the same preference monitor for edits. Compare each row under that lock. */
private fun playbackSection(
    name: String, prefs: SharedPreferences, validate: (JSONObject) -> Unit,
    prefix: String = "", prepare: () -> Unit = {}, recoverKeys: ((Set<String>, Set<String>) -> PersonalRecovery)? = null,
    record: (Any?) -> JSONObject? = { raw -> (raw as? String)?.let(::JSONObject) },
    write: SharedPreferences.Editor.(String, JSONObject) -> Unit = { id, row -> putString(id, row.toString()) },
): PersonalSection = PersonalSection("playback", name, snapshot = {
    prepare()
    buildMap {
        for ((key, raw) in prefs.all) {
            if (!key.startsWith(prefix)) continue
            val id = key.removePrefix(prefix)
            if (hashKey.matches(id)) record(raw)?.let { put(id, it) }
        }
    }
}, validate = { id, row ->
    require(hashKey.matches(id))
    validate(row)
}, apply = { changes ->
    synchronized(prefs) {
        val rows = prefs.all
        val editor = prefs.edit()
        var changed = false
        for ((id, edit) in changes) {
            require(hashKey.matches(id))
            val key = prefix + id
            val stored = rows[key]
            val current = record(stored)
            // Old season and offset rows share a file but use disjoint, typed hash domains.
            if ((stored != null && current == null) || !sameRecord(current, edit.before)) continue
            val after = edit.after
            if (after == null) editor.remove(key) else {
                validate(after)
                editor.write(key, after)
            }
            changed = true
        }
        if (changed) check(editor.commit()) { "Could not save playback preferences" }
    }
}, recoverKeys = recoverKeys)

private fun integer(value: Any): Long = when (value) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("Expected an integer")
}

private fun validateMarks(row: JSONObject) {
    require(row.keys().asSequence().all { it == "points" || it == "a" || it == "b" })
    val points = row.getJSONArray("points")
    require(points.length() <= 64)
    var last = -1L
    for (i in 0 until points.length()) {
        val position = integer(points.get(i))
        require(position > last)
        last = position
    }
    fun endpoint(key: String) = if (!row.has(key)) null else integer(row.get(key)).also { require(it >= 0L) }
    val a = endpoint("a")
    val b = endpoint("b")
    require(points.length() > 0 || a != null || b != null)
    require(a == null || b == null || b - a >= 250L)
}

private fun validateSkips(row: JSONObject) {
    require(row.length() > 0 && row.keys().asSequence().all { it == "intro" || it == "outro" })
    fun interval(key: String): LongRange? {
        if (!row.has(key)) return null
        val times = row.getJSONObject(key)
        val start = integer(times.get("start"))
        val end = integer(times.get("end"))
        require(times.length() == 2 && start in 0L..86_400_000L && end in 1L..86_400_000L && start < end)
        return start..end
    }
    val intro = interval("intro")
    val outro = interval("outro")
    require(intro == null || outro == null || intro.last <= outro.first)
}

private fun validateSeason(row: JSONObject) {
    val title = row.get("title") as String
    require(row.length() == 2 && !addressInTitle.containsMatchIn(title))
    val episodes = row.getJSONObject("episodes")
    require(episodes.length() > 0)
    for (slot in episodes.keys()) require(episodeSlot.matches(slot) && integer(episodes.get(slot)) > 0L)
}
