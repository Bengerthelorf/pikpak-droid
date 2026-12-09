package com.snaix.pikpak

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.widget.Toolbar
import androidx.core.view.allViews
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlaybackToolsTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val target = instrument.targetContext
    private val resolver = target.contentResolver
    private val sample = Uri.parse("android.resource://${instrument.context.packageName}/raw/export_keyframes")

    @Test fun marksAndRepeatIntentionStayWithTheMediaAndAccount() {
        WorkspaceFixtureApplication(target).use { fixture ->
            val first = PlaybackMarkKey("a", "cloud:stable-file")
            val saved = PlaybackMarks(listOf(700L), 1_000L, 4_000L)
            PlaybackMarkStore(fixture).save(first, saved)
            val reopened = PlaybackMarkStore(fixture)
            assertEquals(saved, reopened.read(first))
            assertEquals(PlaybackMarks(), reopened.read(first.copy(owner = "b")))
            assertEquals(PlaybackMarks(), reopened.read(first.copy(media = "cloud:next-episode")))
            assertEquals(PlaybackMarks(), reopened.read(first.copy(owner = null)))
            assertNull(saved.copy(b = 1_000L).range(5_000L))
            assertNull(saved.copy(b = 999L).range(5_000L))
            assertNull(saved.range(3_900L))
            val range = checkNotNull(saved.range(4_000L))
            val loop = PlaybackLoop()
            assertEquals(1_000L, loop.start(range, 0L))
            assertFalse(loop.userSeek(1_000L))
            assertNull(loop.repeat(3_999L, 4_000L))
            assertEquals(1_000L, loop.repeat(4_000L, 4_000L))
            assertNull(loop.repeat(4_000L, 4_000L))
            loop.sourceChanged()
            assertEquals(range, loop.range)
            assertEquals(1_000L, loop.repeat(4_000L, 4_000L))
            assertTrue(loop.userSeek(500L))
            assertNull(loop.range)
            loop.start(range, 1_000L)
            loop.stop()
            assertNull(loop.repeat(4_000L, 4_000L))
            reopened.forget("a")
            assertEquals(PlaybackMarks(), reopened.read(first))
        }
    }

    @Test fun playerMenuRunsTheLoopAndManualSeekOutsideDisablesIt() {
        val owner = TransferHistory(target).verifiedAccountScope()
        val key = PlaybackMarkKey(owner, "local:$sample")
        val store = PlaybackMarkStore(target)
        val before = store.read(key)
        store.save(key, PlaybackMarks())
        try {
            launchFixtureActivity(PlaybackActivity::class.java, PlaybackActivity.localIntent(target, sample, "QA export source"))
                .use { screen ->
                    await(screen, "load local playback") { it.miniPlayer.playbackState == Player.STATE_READY }
                    screen.onActivity { it.miniPlayer.pause(); it.miniPlayer.seekTo(2_000L) }
                    await(screen, "seek to A") { it.miniPlayer.playbackState == Player.STATE_READY }
                    menu(screen, R.id.playback_marks_action)
                    tap(screen, R.string.playback_bookmark_add)
                    tap(screen, R.string.playback_loop_a)
                    closeDialog(screen)
                    screen.onActivity { it.miniPlayer.seekTo(3_200L) }
                    await(screen, "seek to B") { it.miniPlayer.playbackState == Player.STATE_READY }
                    menu(screen, R.id.playback_marks_action)
                    tap(screen, R.string.playback_loop_b)
                    val saved = store.read(key)
                    val a = checkNotNull(saved.a)
                    val b = checkNotNull(saved.b)
                    assertTrue("bookmark captured the current timeline", abs(saved.bookmarks.single() - 2_000L) <= 30L)
                    assertTrue("A captured the current timeline", abs(a - 2_000L) <= 30L)
                    assertTrue("B captured the current timeline", abs(b - 3_200L) <= 30L)
                    var repeats = 0
                    screen.onActivity {
                        it.miniPlayer.addListener(object : Player.Listener {
                            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                                if (reason == Player.DISCONTINUITY_REASON_SEEK && old.positionMs >= b && new.positionMs == a) repeats++
                            }
                        })
                    }
                    tap(screen, R.string.playback_loop_on)
                    screen.onActivity {
                        it.applyEpisodeSkipRules(EpisodeSkipRules(intro = SkipInterval(2_200, 4_500)))
                        it.miniPlayer.play()
                    }
                    await(screen, "play twice through B even with an overlapping intro") { repeats >= 2 }
                    screen.onActivity { it.miniPlayer.pause() }
                    val paused = screen.onActivity { it.miniPlayer.currentPosition }
                    SystemClock.sleep(500)
                    assertEquals(paused, screen.onActivity { it.miniPlayer.currentPosition })
                    screen.onActivity { it.miniPlayer.seekTo(5_000L); it.miniPlayer.play() }
                    await(screen, "continue outside the loop") { it.miniPlayer.currentPosition >= 5_300L }
                    menu(screen, R.id.playback_marks_action)
                    screen.onActivity { assertTrue(currentList()?.let { find(it, R.string.playback_loop_on) >= 0 } == true) }
                    closeDialog(screen)
                    menu(screen, R.id.playback_export_action)
                    screen.onActivity {
                        val choices = checkNotNull(currentList())
                        assertTrue(find(choices, R.string.playback_export_photo) >= 0)
                        assertTrue(find(choices, R.string.playback_export_clip) >= 0)
                    }
                    closeDialog(screen)
                    assertEquals(saved, store.read(key))

                    val duration = screen.onActivity { it.miniPlayer.duration }
                    val nearEnd = duration - 1_200L
                    store.save(key, saved.copy(a = nearEnd, b = duration))
                    var endRepeats = 0
                    screen.onActivity {
                        it.miniPlayer.addListener(object : Player.Listener {
                            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                                if (reason == Player.DISCONTINUITY_REASON_SEEK && old.positionMs >= duration - 60L &&
                                    new.positionMs == nearEnd) endRepeats++
                            }
                        })
                    }
                    menu(screen, R.id.playback_marks_action)
                    tap(screen, R.string.playback_loop_on)
                    await(screen, "looping at end keeps the same media playing") {
                        endRepeats >= 1 && it.miniPlayer.isPlaying && it.miniPlayer.currentPosition >= nearEnd
                    }
                }
        } finally { store.save(key, before) }
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun publishedJpegAndMp4KeepTheKeyframeBoundsAndAudioVideoTimeline() = runBlocking {
        val prefix = "PikPak-QA-${UUID.randomUUID()}"
        val exports = LocalVideoExports(target, namePrefix = prefix)
        val generated = mutableListOf<Uri>()
        try {
            val plan = exports.plan(sample, 2_650, 5_100)
            assertEquals(2_000_000L, plan.startUs)
            assertEquals(6_000_000L, plan.endUs)
            val jpeg = exports.screenshot(sample, 2_500, ExportFolder.Pictures) { true }.also(generated::add)
            val nextJpeg = exports.screenshot(sample, 2_500, ExportFolder.Pictures) { true }.also(generated::add)
            assertNotEquals(jpeg, nextJpeg)
            assertNotEquals(published(jpeg, ExportFolder.Pictures), published(nextJpeg, ExportFolder.Pictures))
            val decoded = resolver.openInputStream(jpeg).use { BitmapFactory.decodeStream(it) }
            requireNotNull(decoded)
            try { assertEquals(160, decoded.width); assertEquals(96, decoded.height) } finally { decoded.recycle() }
            val mp4 = exports.clip(sample, 2_650, 5_100, plan, ExportFolder.Movies) { true }.also(generated::add)
            assertTrue(published(mp4, ExportFolder.Movies).endsWith(".mp4"))
            val expected = packets(sample, plan.startUs, plan.endUs)
            val actual = packets(mp4, 0, Long.MAX_VALUE)
            assertEquals(setOf("video/avc", "audio/mp4a-latm"), actual.keys)
            for ((track, list) in expected) {
                val copy = actual.getValue(track)
                assertEquals("$track packet bytes", list.map(Packet::digest), copy.map(Packet::digest))
                assertTrue("$track timing on the common source clock", list.zip(copy).all { (a, b) -> abs(a.time - b.time) <= 1_000L })
            }
            val audioStart = actual.getValue("audio/mp4a-latm").first().time
            val videoStart = actual.getValue("video/avc").first().time
            assertTrue(audioStart - videoStart in 0L..22_000L)
            instrument.sendStatus(2, Bundle().apply {
                putString("exportEvidence", "Requested 2650–5100 ms; output 2000–6000 ms; video first PTS=${videoStart}us; " +
                    "audio first PTS=${audioStart}us; SHA-256 and timestamps matched ${plan.sampleCount} packets.")
            })
        } finally {
            generated.forEach { resolver.delete(it, null, null) }
            val leftovers = tagged(prefix)
            leftovers.forEach { resolver.delete(it, null, null) }
            assertTrue("completed and pending QA media were removed", leftovers.isEmpty())
        }
        assertTrue(tagged(prefix).isEmpty())
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun cancelledOrUnwritableExportsDoNotPublishOrRetainPendingFiles() = runBlocking {
        val prefix = "PikPak-QA-${UUID.randomUUID()}"
        val exports = LocalVideoExports(target, namePrefix = prefix)
        val lowSpace = LocalVideoExports(target, available = { 0L }, namePrefix = prefix)
        val plan = exports.plan(sample, 2_650, 5_100)
        try {
            assertTrue(runCatching { lowSpace.clip(sample, 2_650, 5_100, plan, ExportFolder.Movies) { true } }
                .exceptionOrNull() is TransferSpaceExhausted)
            assertTrue(runCatching { exports.screenshot(Uri.parse("content://media/external_primary/video/media/-1"),
                1_000, ExportFolder.Pictures) { true } }.isFailure)
            assertTrue(runCatching { exports.plan(sample, 5_100, 2_650) }.exceptionOrNull() is VideoExportInterval)
            assertFalse(LocalVideoExports.accepts(Uri.parse("https://example.invalid/unavailable.mp4")))
            var checks = 0
            lateinit var saving: Deferred<Uri>
            saving = async(start = CoroutineStart.LAZY) {
                exports.clip(sample, 2_650, 5_100, plan, ExportFolder.Movies) {
                    if (++checks == 2) saving.cancel()
                    true
                }
            }
            saving.start()
            assertTrue(runCatching { saving.await() }.exceptionOrNull() is CancellationException)
            assertEquals(2, checks)
            assertTrue("publication and pending row cleanup", tagged(prefix).isEmpty())
        } finally {
            tagged(prefix).forEach { resolver.delete(it, null, null) }
        }
    }

    private data class Packet(val time: Long, val digest: String)

    private fun packets(uri: Uri, fromUs: Long, toUs: Long): Map<String, List<Packet>> {
        val extractor = MediaExtractor()
        try {
            checkNotNull(resolver.openAssetFileDescriptor(uri, "r")).use {
                if (it.declaredLength < 0) extractor.setDataSource(it.fileDescriptor)
                else extractor.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
            }
            val tracks = (0 until extractor.trackCount).associateWith {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }.filterValues { it.startsWith("video/") || it.startsWith("audio/") }
            tracks.keys.forEach(extractor::selectTrack)
            val result = mutableMapOf<String, MutableList<Packet>>()
            val buffer = ByteBuffer.allocate(128 * 1024)
            while (extractor.sampleTrackIndex >= 0) {
                val time = extractor.sampleTime
                if (time in fromUs until toUs) {
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    val hash = MessageDigest.getInstance("SHA-256").apply { update(buffer.array(), 0, size) }
                    result.getOrPut(tracks.getValue(extractor.sampleTrackIndex), ::mutableListOf)
                        .add(Packet(time - fromUs, hash.digest().joinToString("") { "%02x".format(it) }))
                }
                extractor.advance()
            }
            return result.mapValues { it.value.sortedBy(Packet::time) }
        } finally { extractor.release() }
    }

    private fun published(uri: Uri, folder: ExportFolder): String {
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING)
        return checkNotNull(resolver.query(uri, columns, null, null, null)).use {
            check(it.moveToFirst())
            assertEquals(folder.path, it.getString(1))
            assertEquals(0, it.getInt(2))
            it.getString(0)
        }
    }

    private fun tagged(prefix: String): List<Uri> = listOf(
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
    ).flatMap { base ->
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$prefix%"))
        }
        checkNotNull(resolver.query(base, arrayOf(MediaStore.MediaColumns._ID), args, null)).use {
            buildList { while (it.moveToNext()) add(Uri.withAppendedPath(base, it.getLong(0).toString())) }
        }
    }

    private fun menu(screen: FixtureActivity<PlaybackActivity>, id: Int) {
        screen.onActivity { activity ->
            val toolbar = activity.window.decorView.allViews.filterIsInstance<Toolbar>().first()
            assertTrue(toolbar.menu.performIdentifierAction(id, 0))
        }
    }

    private fun currentList() = WindowInspector.getGlobalWindowViews().asSequence()
        .flatMap { it.allViews }.filterIsInstance<ListView>().lastOrNull { it.isShown }

    private fun find(list: ListView, res: Int): Int {
        val prefix = target.resources.getString(res).substringBefore('%')
        return (0 until list.count).firstOrNull { list.adapter.getItem(it).toString().startsWith(prefix) } ?: -1
    }

    private fun tap(screen: FixtureActivity<PlaybackActivity>, res: Int) {
        screen.onActivity {
            val list = checkNotNull(currentList())
            val index = find(list, res)
            assertTrue("missing menu row for ${target.resources.getResourceEntryName(res)}", index >= 0)
            assertTrue(list.performItemClick(null, index, list.adapter.getItemId(index)))
        }
    }

    private fun closeDialog(screen: FixtureActivity<PlaybackActivity>) {
        screen.onActivity {
            val button = WindowInspector.getGlobalWindowViews().asSequence()
                .mapNotNull { it.findViewById<TextView>(android.R.id.button2) }.last { it.isShown }
            assertTrue(button.performClick())
        }
    }

    private fun await(screen: FixtureActivity<PlaybackActivity>, step: String, condition: (PlaybackActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 9_000
        do {
            if (screen.onActivity(condition)) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < end)
        assertTrue(step, screen.onActivity(condition))
    }
}
