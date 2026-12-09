package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

@OptIn(UnstableApi::class)
class PlaybackNetworkTest {
    @get:org.junit.Rule val qualityPreferences = IsolatedQualitySettings()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val file = CloudFile("movie", "Fixture.mp4", false)

    @Test fun measurementCountsPlaybackStallSeparatelyFromStartupAndSeek() {
        var clock = 10_000L
        val metrics = PlaybackNetworkMetrics(instrument.targetContext) { clock }
        metrics.source(1, Uri.parse("https://fixture.invalid/video.mp4"), PlaybackMilestone.Open, openedAt = 9_900)
        metrics.buffering(1, Player.STATE_BUFFERING, true)
        clock += 250
        metrics.rendered(1, clock)
        assertEquals(350L, metrics.snapshot().single().milliseconds)
        clock += 100
        metrics.buffering(1, Player.STATE_BUFFERING, true)
        clock += 400
        metrics.buffering(1, Player.STATE_READY, true)
        assertEquals(PlaybackMilestone.Buffer, metrics.snapshot().last().event)
        assertEquals(400L, metrics.snapshot().last().milliseconds)
        metrics.seek(1)
        metrics.buffering(1, Player.STATE_BUFFERING, true)
        metrics.rendered(0, clock + 10)
        metrics.rendered(1, clock + 45)
        assertEquals(PlaybackMilestone.Seek, metrics.snapshot().last().event)
        assertEquals(45L, metrics.snapshot().last().milliseconds)
        assertEquals(3, metrics.snapshot().size)
    }

    @Test fun boundedRangeAndDiskIsolationAreVerifiedAgainstRealHttps() {
        WorkspaceFixtureApplication(instrument.targetContext).use { app ->
            val pattern = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
            fixture(pattern) { origin, hits ->
                val upstream = DataSource.Factory { PlaybackHttpSource { true } }
                val ignored = origin.resolve("/ignore.mp4")
                val part = upstream.createDataSource().readAll(DataSpec.Builder().setUri(ignored).setPosition(401).setLength(97).build())
                assertTrue(part.contentEquals(pattern.copyOfRange(401, 498)))
                val start = PlaybackHttpSource.MAX_IGNORED_PREFIX + 1
                val failure = runCatching {
                    upstream.createDataSource().readAll(DataSpec.Builder().setUri(ignored).setPosition(start).setLength(4).build())
                }.exceptionOrNull()
                assertEquals(StreamFailure.Range, classifyStreamFailure(checkNotNull(failure)))
                val proper = origin.resolve("/valid.mp4")
                val properSlice = upstream.createDataSource().readAll(DataSpec.Builder().setUri(proper).setPosition(start).setLength(11).build())
                assertTrue(properSlice.contentEquals(pattern.copyOfRange(start.toInt(), start.toInt() + 11)))
                val redirect = origin.resolve("/redirect.mp4")
                val disk = PlaybackDisk(app, capacity = 6L shl 20)
                val a = scope("account-a", file.id, redirect)
                val b = scope("account-b", file.id, redirect)
                val other = scope("account-a", "another-movie", redirect)
                val span = DataSpec.Builder().setUri(redirect).setPosition(0).setLength(4_096).build()
                fun read(key: PlaybackCacheMedia) = disk.source(key, redirect, upstream) {}.createDataSource().readAll(span)
                val before = hits("/redirect.mp4")
                assertTrue(read(a).contentEquals(pattern.copyOf(4096)))
                assertTrue(read(a).contentEquals(pattern.copyOf(4096)))
                assertEquals(before + 1, hits("/redirect.mp4"))
                read(b)
                read(other)
                assertEquals(before + 3, hits("/redirect.mp4"))
                assertTrue(disk.clear("account-a", file.id))
                read(b)
                read(other)
                assertEquals(before + 3, hits("/redirect.mp4"))
                read(a)
                assertEquals(before + 4, hits("/redirect.mp4"))

                val limited = PlaybackDisk(app, capacity = 8_192, name = "small-capacity")
                for (item in listOf(a, b, other, a)) limited.source(item, redirect, upstream) {}.createDataSource().readAll(span)
                // Three 4 KiB entries cannot live under the 8 KiB bound, so the first item downloads again.
                assertEquals(before + 8, hits("/redirect.mp4"))
                val stale = runCatching { PlaybackHttpSource { false }.open(span) }.exceptionOrNull()
                assertTrue(stale is java.io.InterruptedIOException)
            }
        }
    }

    @Test fun switchingSourceCancelsAnOutstandingResponse() {
        val waiting = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val outcome = java.util.concurrent.atomic.AtomicReference<Result<ByteArray>>()
        fixture(byteArrayOf(1), before = {
            waiting.countDown()
            releaseServer.await(8, TimeUnit.SECONDS)
        }) { origin, _ ->
            val scope = PlaybackReadScope()
            val worker = thread(isDaemon = true) {
                outcome.set(runCatching {
                    PlaybackHttpSource(scope) { true }.readAll(
                        DataSpec.Builder().setUri(origin.resolve("/blocked.mp4")).build(),
                    )
                })
                finished.countDown()
            }
            try {
                assertTrue(waiting.await(3, TimeUnit.SECONDS))
                scope.cancel()
                assertTrue("Socket was cancelled before releasing the server", finished.await(3, TimeUnit.SECONDS))
                assertTrue(checkNotNull(outcome.get()).isFailure)
            } finally {
                releaseServer.countDown()
                worker.join(2_000)
            }
        }
    }

    @Test fun playerRecordsColdWarmSeekAndProxyWithoutLoggingTheLink() {
        val bytes = media()
        fixture(bytes) { origin, hits ->
            val url = origin.resolve("/valid.mp4?private-token=fixture-secret")
            val account = "network-fixture-${UUID.randomUUID()}"
            try {
                withPlayer(url, account) { screen ->
                    val cold = awaitSample(screen, PlaybackMilestone.Open)
                    assertFalse(cold.cached)
                    assertEquals("direct", cold.route)
                    screen.onActivity {
                        it.miniPlayer.pause()
                        it.miniPlayer.seekTo(4_000)
                    }
                    val seek = awaitSample(screen, PlaybackMilestone.Seek)
                    assertEquals("direct", seek.route)
                    receipt("cold", cold)
                    receipt("seek", seek)
                }
                val end = hits("/valid.mp4")
                withPlayer(url, account) { screen ->
                    val warm = awaitSample(screen, PlaybackMilestone.Open)
                    assertTrue(warm.cached)
                    assertEquals(end, hits("/valid.mp4"))
                    receipt("warm", warm)
                }
                loopbackProxy(url) { proxyRequests ->
                    withPlayer(url, null) { screen ->
                        val proxied = awaitSample(screen, PlaybackMilestone.Open)
                        assertEquals("proxy", proxied.route)
                        assertTrue(proxyRequests.get() > 0)
                        receipt("proxy", proxied)
                    }
                }
            } finally {
                (instrument.targetContext.applicationContext as DroidApplication).playbackDisk.forget(account)
            }
        }
    }

    @Test fun expiredLinkRefreshPreservesPausedPositionAndTruncatedResponseRetries() {
        val startOld = CountDownLatch(1)
        val sendOld = CountDownLatch(1)
        fixture(media(), before = { path ->
            if (path == "/expired.mp4") {
                startOld.countDown()
                check(sendOld.await(6, TimeUnit.SECONDS))
            }
        }) { origin, hits ->
            val oldUrl = origin.resolve("/expired.mp4")
            val updated = origin.resolve("/valid.mp4")
            WorkspaceFixtureApplication(instrument.targetContext).use { app ->
                val store = PlaybackQueues(app)
                val access = PlaybackAccess("refresh-fixture", null, 1)
                val video = QueueVideo(file.id, file.name, "fixture")
                val queue = store.replace(access.owner, VideoQueue(listOf(video), file.id))
                val refreshed = AtomicInteger()
                PlaybackQueueHandoffs.offer(queue, PlaybackQueueSession(access, store, { access },
                    refresh = { id, _, _ ->
                        assertEquals(video.id, id)
                        refreshed.incrementAndGet()
                        links(updated)
                    }) { _, _ -> error("Refresh should preserve the current episode") })
                val intent = playIntent(oldUrl, null, queue.id, position = 2_500)
                try {
                    launchFixtureActivity(PlaybackActivity::class.java, intent).use { screen ->
                        assertTrue(startOld.await(4, TimeUnit.SECONDS))
                        screen.onActivity {
                            val player = it.miniPlayer
                            player.pause()
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                        }
                        sendOld.countDown()
                        val recover = awaitSample(screen, PlaybackMilestone.Reconnect)
                        screen.onActivity {
                            assertEquals(file.id, it.miniPlayer.currentMediaItem?.mediaId)
                            assertEquals(2_500L, it.miniPlayer.currentPosition)
                            assertFalse(it.miniPlayer.playWhenReady)
                            assertTrue(C.TRACK_TYPE_TEXT in it.miniPlayer.trackSelectionParameters.disabledTrackTypes)
                            assertTrue(it.playbackNetworkSamples().any { sample -> sample.failure == StreamFailure.Expired })
                        }
                        assertEquals(1, refreshed.get())
                        receipt("expired-then-fresh", recover)
                    }
                } finally {
                    sendOld.countDown()
                    (instrument.targetContext.applicationContext as DroidApplication).playbackDisk.forget(access.owner)
                }
            }
            withPlayer(origin.resolve("/interrupted.mp4"), null) { screen ->
                val recovered = awaitSample(screen, PlaybackMilestone.Open)
                assertTrue(hits("/interrupted.mp4") >= 2)
                assertTrue(recovered.readFailures >= 1)
                receipt("disconnected-and-retried", recovered)
            }
        }
    }

    @Test fun playbackAutomaticallyYieldsAnActiveDownloadAndKeepsUserPause() {
        val running = AtomicBoolean()
        val downloads = ConcurrentHashMap<String, AtomicInteger>()
        val firstAttempt = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val manualStarted = CountDownLatch(1)
        WorkspaceFixtureApplication(instrument.targetContext).use { app ->
            val history = TransferHistory(app).apply { authenticate("playback-yield@example.invalid") {} }
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            fixture(media(), before = { path ->
                if (path == "/contended.mp4") {
                    val until = SystemClock.elapsedRealtime() + 6_000L
                    while (running.get() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(15)
                    check(!running.get()) { "Playback did not yield the download" }
                }
            }) { origin, _ ->
                withPlayer(origin.resolve("/solo.mp4"), null) {
                    receipt("solo", awaitSample(it, PlaybackMilestone.Open))
                }
                val gateway = object : Gateway {
                    override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                        "init" -> true
                        "files", "starred", "tasks" -> JSONArray()
                        "info" -> JSONObject().put("id", file.id).put("name", file.name)
                            .put("kind", "drive#file").put("parent_id", "")
                        "links" -> links(origin.resolve("/contended.mp4"))
                        else -> error("Unexpected fixture operation $operation")
                    }

                    override fun transfer(operation: String, control: TransferControl, progress: TransferProgress,
                        vararg args: Pair<String, Any?>) {
                        val fields = args.toMap()
                        val id = fields.getValue("id") as String
                        val staged = File(fields.getValue("path") as String)
                        val partial = File(staged.parentFile, "${staged.name}.part")
                        val attempt = downloads.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
                        if (attempt == 1) {
                            partial.writeText("part")
                            val stop = CountDownLatch(1)
                            control.attach(stop::countDown) { progress.copy(bytes = 4, byteTotal = 7) }
                            try {
                                if (id == "manual") manualStarted.countDown()
                                else { running.set(true); firstAttempt.countDown() }
                                check(stop.await(9, TimeUnit.SECONDS))
                                control.checkpoint()
                            } finally {
                                control.detach()
                                if (id == "automatic") { running.set(false); stopped.countDown() }
                            }
                        } else {
                            assertEquals("part", partial.readText())
                            staged.writeText("content")
                        }
                    }
                }
                val context = instrument.targetContext
                val account = checkNotNull(history.verifiedAccountScope())
                try {
                    launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { workspace ->
                        val model = workspace.onActivity { activity ->
                            ViewModelProvider(activity, viewModelFactory {
                                initializer { CloudModel(app, api = gateway, transferHistory = history) }
                            })["playback-bandwidth-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                        }
                        val manual = File(app.filesDir, "manual.txt")
                        val automatic = File(app.filesDir, "automatic.txt")
                        waitUntil("fixture authorized") { workspace.onActivity { model.signedIn && !model.loading } }
                        workspace.onActivity { model.export(CloudFile("manual", manual.name, false, bytes = 7), Uri.fromFile(manual)) }
                        assertTrue(manualStarted.await(5, TimeUnit.SECONDS))
                        workspace.onActivity { model.pauseTransfer(model.localTransfers.single().id) }
                        waitUntil("manual pause recorded") {
                            workspace.onActivity { model.localTransfers.single().pauseReason == TransferPauseReason.User }
                        }
                        workspace.onActivity {
                            model.export(CloudFile("automatic", automatic.name, false, bytes = 7), Uri.fromFile(automatic))
                        }
                        assertTrue(firstAttempt.await(5, TimeUnit.SECONDS))
                        awaitFixtureActivity(PlaybackActivity::class.java) {
                            workspace.onActivity { CloudActions(it, model).openFile(file) }
                        }.use { playback ->
                            assertTrue(stopped.await(5, TimeUnit.SECONDS))
                            receipt("simultaneous-download-yield", awaitSample(playback, PlaybackMilestone.Open))
                            waitUntil("player resumed the checkpoint after stable playback") {
                                workspace.onActivity {
                                    model.localTransfers.any { it.status == TransferStatus.Completed } &&
                                        model.localTransfers.any { it.status == TransferStatus.Paused && it.pauseReason == TransferPauseReason.User }
                                }
                            }
                            playback.onActivity { it.closePlayback() }
                        }
                        assertEquals("content", automatic.readText())
                        assertFalse(manual.exists())
                        assertEquals(2, downloads["automatic"]?.get())
                        assertEquals(1, downloads["manual"]?.get())
                    }
                } finally {
                    (context.applicationContext as DroidApplication).playbackDisk.forget(account)
                }
            }
        }
    }

    private fun media(): ByteArray {
        val ctx = instrument.context
        val raw = ctx.resources.getIdentifier("native_playback", "raw", ctx.packageName)
        return ctx.resources.openRawResource(raw).use { it.readBytes() }
    }

    private fun withPlayer(url: Uri, account: String?, run: (FixtureActivity<PlaybackActivity>) -> Unit) {
        launchFixtureActivity(PlaybackActivity::class.java, playIntent(url, account)).use(run)
    }

    private fun playIntent(url: Uri, account: String?, queue: String? = null, position: Long = 0) =
        PlaybackActivity.intent(instrument.targetContext, file, links(url), emptyList(),
            watchStart = WatchStart(position, false), queueId = queue).apply {
            removeExtra("accountGeneration")
            putExtra("playbackAccountScope", account.orEmpty())
        }

    private fun links(url: Uri) = JSONObject().put("play", JSONArray().put(JSONObject().put("available", true)
        .put("url", url.toString()).put("media_id", "fixture-rendition").put("label", "Fixture")))

    private fun scope(owner: String, id: String, address: Uri) =
        checkNotNull(PlaybackCacheMedia.from(owner, id, PlaybackSource("Fixture", address, mediaId = "fixture-rendition"), "v1"))

    private fun awaitSample(screen: FixtureActivity<PlaybackActivity>, event: PlaybackMilestone): PlaybackNetworkSample {
        var sample: PlaybackNetworkSample? = null
        waitUntil("player sample $event") {
            sample = screen.onActivity { it.playbackNetworkSamples().firstOrNull { entry -> entry.event == event } }
            sample != null
        }
        return checkNotNull(sample)
    }

    private fun waitUntil(label: String, check: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 12_000L
        while (SystemClock.elapsedRealtime() < until) {
            if (check()) return
            SystemClock.sleep(30)
        }
        error("Expected $label")
    }

    private fun receipt(label: String, value: PlaybackNetworkSample) {
        assertFalse(value.toString().contains("fixture-secret"))
        Log.i("PlaybackFixture", "$label ${value.event} ${value.milliseconds} ms route=${value.route} cache=${value.cached} readFailures=${value.readFailures}")
        println("PlaybackFixture $label ${value.event} ${value.milliseconds} ms route=${value.route} cache=${value.cached} readFailures=${value.readFailures}")
    }

    private fun DataSource.readAll(spec: DataSpec): ByteArray = try {
        open(spec)
        val output = java.io.ByteArrayOutputStream()
        val block = ByteArray(4096)
        while (true) {
            val count = read(block, 0, block.size)
            if (count < 0) break
            output.write(block, 0, count)
        }
        output.toByteArray()
    } finally { close() }

    private class Origin(private val port: Int) {
        fun resolve(path: String) = Uri.parse("https://127.0.0.1:$port$path")
    }

    private fun fixture(
        bytes: ByteArray, before: (String) -> Unit = {}, run: (Origin, (String) -> Int) -> Unit,
    ) {
        val tls = loopbackTls(instrument.context)
        val hitCounts = ConcurrentHashMap<String, AtomicInteger>()
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        tls.serverSocketFactory.createServerSocket(0, 8, LOOPBACK).use { server ->
            val acceptor = thread(name = "Playback HTTPS fixture", isDaemon = true) {
                while (!server.isClosed) {
                    val connection = runCatching { server.accept() }.getOrNull() ?: break
                    thread(name = "Playback fixture request", isDaemon = true) {
                        connection.use { socket ->
                            runCatching {
                                socket.soTimeout = 7_000
                                val lines = socket.getInputStream().bufferedReader()
                                val request = lines.readLine() ?: return@use
                                val path = request.split(' ')[1].substringBefore('?')
                                val headers = generateSequence { lines.readLine()?.takeIf(String::isNotEmpty) }.toList()
                                val attempt = hitCounts.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
                                before(path)
                                val range = headers.firstOrNull { it.startsWith("Range: bytes=", true) }
                                    ?.substringAfter('=').orEmpty()
                                val ignored = path == "/ignore.mp4"
                                val start = if (ignored) 0 else range.substringBefore('-').toIntOrNull() ?: 0
                                val end = if (ignored) bytes.lastIndex else range.substringAfter('-', "").toIntOrNull()
                                    ?.coerceAtMost(bytes.lastIndex) ?: bytes.lastIndex
                                val response = when {
                                    path == "/expired.mp4" -> "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n"
                                    path == "/redirect.mp4" -> "HTTP/1.1 302 Found\r\nLocation: /valid.mp4?token=fixture-secret\r\nContent-Length: 0\r\n"
                                    start >= bytes.size -> "HTTP/1.1 416 Requested Range Not Satisfiable\r\nContent-Range: bytes */${bytes.size}\r\nContent-Length: 0\r\n"
                                    else -> buildString {
                                        if (range.isNotEmpty() && !ignored) {
                                            append("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${bytes.size}\r\n")
                                        } else append("HTTP/1.1 200 OK\r\n")
                                        append("Content-Type: video/mp4\r\nContent-Length: ${end - start + 1}\r\n")
                                    }
                                }
                                socket.getOutputStream().apply {
                                    write((response + "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                    if (response.startsWith("HTTP/1.1 20") && !(path == "/interrupted.mp4" && attempt == 1)) {
                                        write(bytes, start, end - start + 1)
                                    }
                                    flush()
                                }
                            }
                        }
                    }
                }
            }
            try {
                HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
                run(Origin(server.localPort)) { path -> hitCounts[path]?.get() ?: 0 }
            } finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(previous)
                server.close()
                acceptor.join(2_000)
            }
        }
    }

    private fun loopbackProxy(origin: Uri, run: (AtomicInteger) -> Unit) {
        val previous = ProxySelector.getDefault()
        val hits = AtomicInteger()
        ServerSocket(0, 4, LOOPBACK).use { server ->
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK, server.localPort))
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> =
                    if (uri.host == origin.host && uri.port == origin.port) listOf(proxy)
                    else previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
            })
            val acceptor = thread(name = "Playback proxy fixture", isDaemon = true) {
                while (!server.isClosed) {
                    val connection = runCatching { server.accept() }.getOrNull() ?: break
                    thread(name = "Playback CONNECT", isDaemon = true) {
                        runCatching {
                            connection.use { client ->
                                client.soTimeout = 6_000
                                val input = client.getInputStream()
                                val request = StringBuilder()
                                while (!request.endsWith("\r\n\r\n") && request.length < 16_384) {
                                    val byte = input.read()
                                    if (byte < 0) throw EOFException()
                                    request.append(byte.toChar())
                                }
                                check(request.startsWith("CONNECT 127.0.0.1:${origin.port} "))
                                Socket(LOOPBACK, origin.port).use { target ->
                                    client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                                    client.getOutputStream().flush()
                                    hits.incrementAndGet()
                                    val upload = thread(isDaemon = true) { runCatching { input.copyTo(target.getOutputStream()) } }
                                    target.getInputStream().copyTo(client.getOutputStream())
                                    client.shutdownInput()
                                    upload.join(500)
                                }
                            }
                        }
                    }
                }
            }
            try { run(hits) }
            finally {
                ProxySelector.setDefault(previous)
                server.close()
                acceptor.join(2_000)
            }
        }
    }

    companion object {
        private val LOOPBACK = InetAddress.getByName("127.0.0.1")
    }
}
