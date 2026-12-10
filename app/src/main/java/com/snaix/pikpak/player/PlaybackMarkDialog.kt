package com.snaix.pikpak.player

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.Player
import com.snaix.pikpak.R

internal fun Context.showPlaybackMarks(
    player: Player,
    marks: PlaybackMarks,
    playbackLoop: PlaybackLoop,
    current: () -> Boolean,
    persist: (PlaybackMarks) -> Unit,
    reopen: () -> Unit,
    seek: (Long) -> Unit,
    startLoop: (PlaybackLoopRange) -> Unit,
) {
    fun clock(position: Long) = elapsedPlaybackTime(position)
    fun save(value: PlaybackMarks) {
        persist(value)
        reopen()
    }
    fun setPoint(start: Boolean) {
        val position = player.currentPosition
        val next = if (start) marks.copy(a = position) else marks.copy(b = position)
        if (position !in 0..player.duration || (next.a != null && next.b != null && next.range(player.duration) == null)) {
            Toast.makeText(this, R.string.playback_loop_invalid, Toast.LENGTH_LONG).show()
            return
        }
        playbackLoop.stop()
        save(next)
    }
    val entries = buildList<Pair<String, () -> Unit>> {
        add(getString(R.string.playback_bookmark_add, clock(player.currentPosition)) to {
            if (player.currentPosition in 0..player.duration) save(marks.add(player.currentPosition))
        })
        add(getString(R.string.playback_loop_a, marks.a?.let(::clock) ?: getString(R.string.playback_loop_none)) to { setPoint(true) })
        add(getString(R.string.playback_loop_b, marks.b?.let(::clock) ?: getString(R.string.playback_loop_none)) to { setPoint(false) })
        if (playbackLoop.range != null) add(getString(R.string.playback_loop_off) to { playbackLoop.stop(); reopen() })
        else marks.range(player.duration)?.let { range ->
            add(getString(R.string.playback_loop_on, clock(range.start), clock(range.end)) to {
                startLoop(range)
            })
        }
        if (marks.a != null || marks.b != null) add(getString(R.string.playback_loop_clear) to {
            playbackLoop.stop()
            save(marks.copy(a = null, b = null))
        })
        marks.bookmarks.forEach { point ->
            add(getString(R.string.playback_bookmark_at, clock(point)) to {
                AlertDialog.Builder(this@showPlaybackMarks).setTitle(clock(point))
                    .setPositiveButton(R.string.playback_bookmark_jump) { _, _ ->
                        if (current() && point < player.duration) { seek(point) }
                    }
                    .setNeutralButton(R.string.playback_bookmark_remove) { _, _ ->
                        if (current()) save(marks.copy(bookmarks = marks.bookmarks - point))
                    }.setNegativeButton(R.string.ui_cancel, null).show()
            })
        }
    }
    AlertDialog.Builder(this).setTitle(R.string.playback_marks)
        .setItems(entries.map { it.first }.toTypedArray()) { _, index -> if (current()) entries[index].second() }
        .setNegativeButton(R.string.ui_close, null).show()
}
