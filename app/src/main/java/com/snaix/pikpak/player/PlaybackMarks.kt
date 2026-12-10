package com.snaix.pikpak.player

import android.content.Context
import com.snaix.pikpak.drive.preview.digestKey
import org.json.JSONArray
import org.json.JSONObject

internal data class PlaybackMarkKey(val owner: String?, val media: String)

internal data class PlaybackMarks(
    val bookmarks: List<Long> = emptyList(),
    val a: Long? = null,
    val b: Long? = null,
) {
    fun add(position: Long) = copy(bookmarks = (bookmarks + position).distinct().takeLast(64).sorted())
    fun range(duration: Long): PlaybackLoopRange? {
        val start = a ?: return null
        val end = b ?: return null
        return PlaybackLoopRange(start, end).takeIf { it.valid(duration) }
    }
}

internal data class PlaybackLoopRange(val start: Long, val end: Long) {
    fun valid(duration: Long) = start >= 0L && end <= duration && end > start && end - start >= 250L
    operator fun contains(position: Long) = position >= start && position < end
}

/** Persist endpoints and bookmarks. The decision to repeat never carries to a new episode or player. */
internal class PlaybackMarkStore(private val context: Context) {
    private fun name(owner: String?) = owner?.let { "playback-marks-${digestKey(it)}" } ?: "playback-marks-local"
    private fun prefs(owner: String?) = context.getSharedPreferences(name(owner), Context.MODE_PRIVATE)

    fun read(key: PlaybackMarkKey): PlaybackMarks = runCatching {
        val row = JSONObject(prefs(key.owner).getString(digestKey(key.media), null) ?: return PlaybackMarks())
        val points = row.getJSONArray("points")
        PlaybackMarks((0 until points.length()).mapNotNull { points.optLong(it, -1L).takeIf { value -> value >= 0L } },
            row.optLong("a", -1L).takeIf { it >= 0L }, row.optLong("b", -1L).takeIf { it >= 0L })
    }.getOrDefault(PlaybackMarks())

    fun save(key: PlaybackMarkKey, value: PlaybackMarks) {
        val row = JSONObject().put("points", JSONArray(value.bookmarks)).put("a", value.a).put("b", value.b)
        val editor = prefs(key.owner).edit()
        if (value == PlaybackMarks()) editor.remove(digestKey(key.media))
        else editor.putString(digestKey(key.media), row.toString())
        editor.apply()
    }

    fun forget(owner: String) { prefs(owner).edit().clear().apply() }
}

internal class PlaybackLoop {
    var range: PlaybackLoopRange? = null
        private set
    private var expected: Long? = null

    fun start(value: PlaybackLoopRange, position: Long): Long? {
        range = value
        expected = value.start.takeUnless { position in value }
        return expected
    }

    fun stop() { range = null; expected = null }

    fun sourceChanged() { expected = null }

    fun userSeek(position: Long): Boolean {
        if (expected == position) {
            expected = null
            return false
        }
        expected = null
        if (range?.let { position !in it } == true) stop()
        return true
    }

    fun repeat(position: Long, duration: Long): Long? {
        val active = range ?: return null
        if (!active.valid(duration)) { if (duration > 0L) stop(); return null }
        if (position < active.end || expected != null) return null
        expected = active.start
        return active.start
    }
}
