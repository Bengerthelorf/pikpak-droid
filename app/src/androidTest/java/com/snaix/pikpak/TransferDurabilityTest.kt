package com.snaix.pikpak

import android.net.Uri
import android.os.SystemClock
import android.system.Os
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.FutureTask
import org.junit.Assume.assumeTrue
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferDurabilityTest {
    @Test fun uploadJournalDoesNotResendAFileAfterAnAmbiguousReceipt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        WorkspaceFixtureApplication(context).use { app ->
            val store = DurableUploads(app)
            val uri = Uri.parse("content://upload.fixture/file")
            val initial = store.create(DurableUpload("fixture-a", Folder("target", "Target"), "Fixture",
                listOf(uri), List(3) { index ->
                    val bytes = if (index == 0) "abcdef".toByteArray() else "abcdeg".toByteArray()
                    UploadEntry(uri, "file-$index", null, UploadIdentity.read(bytes.inputStream()) {})
                }))
            assertFalse(store.available(initial))
            assertTrue(store.list("fixture-b").isEmpty())
            val accepted = store.dispatch(initial, 0) {
                assertEquals(UploadReceipt.Dispatching, DurableUploads(app).list(initial.owner).single().entries.first().receipt)
                null
            }
            assertEquals(1, accepted.completed)
            assertFalse(accepted.entries[0].identity == accepted.entries[1].identity)
            var sends = 0
            assertTrue(runCatching { store.dispatch(accepted, 1) { sends++; throw IOException("lost receipt") } }
                .exceptionOrNull() is UploadReceiptUncertain)
            val recovered = DurableUploads(app).list(initial.owner).single()
            assertEquals(listOf(UploadReceipt.Accepted, UploadReceipt.Uncertain, UploadReceipt.Ready),
                recovered.entries.map(UploadEntry::receipt))
            assertTrue(runCatching { store.dispatch(recovered, 1) { sends++; null } }.exceptionOrNull() is UploadReceiptUncertain)
            assertEquals(1, sends)
            assertFalse(recovered.done)
        }
    }

    @Test fun notificationCommandsFollowTheAccountAndTaskRevision() {
        val ref = TransferRef(TaskTab.Download, "fixture-1", "account-a", "session-a")
        val running = LocalTransfer(ref.id, ref.tab, "Fixture", 1, TransferProgress(),
            TransferStatus.Running, canControl = true, controlRevision = 7)
        val pause = checkNotNull(TransferNoticeCommand.forNotice(ref, running))
        assertEquals(TransferAction.Pause, pause.action)
        assertEquals(TransferSession("account-a", "session-a"), pause.session)
        assertTrue(pause.matches(running))
        val paused = running.copy(status = TransferStatus.Paused, pauseReason = TransferPauseReason.User,
            controlRevision = 8)
        val resume = checkNotNull(TransferNoticeCommand.forNotice(ref, paused))
        assertEquals(TransferAction.Resume, resume.action)
        assertFalse(pause.matches(paused))
        assertFalse(resume.matches(running.copy(controlRevision = 9)))
        assertNull(TransferNoticeCommand.forNotice(ref.copy(tab = TaskTab.Upload),
            running.copy(tab = TaskTab.Upload)))
        assertNull(TransferNoticeCommand.forNotice(ref,
            paused.copy(pauseReason = TransferPauseReason.DestinationUnverified)))
    }

    @Test fun notificationActionsAreAbsentWhenPrivateOrBlocked() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ref = TransferRef(TaskTab.Download, "fixture", "dummy-account", "dummy-session")
        val item = LocalTransfer(ref.id, ref.tab, "File", 1, TransferProgress(),
            TransferStatus.Running, canControl = true)
        val notice = TransferNotice(item.title, "State", 12, command = TransferNoticeCommand.forNotice(ref, item))
        val allowed = TransferNoticePolicy(false, false, true, false)
        assertEquals(1, ref.notification(context, notice, allowed).actions.size)
        for (policy in listOf(allowed.copy(appLockEnabled = true), allowed.copy(deviceLocked = true),
            allowed.copy(notificationsAllowed = false))) {
            assertTrue(ref.notification(context, notice, policy).actions.isNullOrEmpty())
        }
    }

    @Test fun playbackRateLetsAnActiveDownloadContinueAndPreservesManualPause() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        WorkspaceFixtureApplication(context).use { app ->
            val history = TransferHistory(app).apply { authenticate("synthetic-rate@example.invalid") {} }
            val updates = Channel<Long>(Channel.UNLIMITED)
            val stopped = CountDownLatch(1)
            val fixture = object : Gateway {
                override val supportsDownloadBodyRate = true
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                    "init" -> true
                    "account" -> JSONObject()
                    else -> JSONArray()
                }
                override fun transfer(operation: String, control: TransferControl, progress: TransferProgress,
                    vararg args: Pair<String, Any?>) {
                    control.attach(stopped::countDown) { progress }
                    control.attachDownloadRate { updates.trySend(it) }
                    try {
                        check(stopped.await(9, TimeUnit.SECONDS))
                        control.checkpoint()
                    } finally {
                        control.detach()
                    }
                }
            }
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            withContext(Dispatchers.Main) {
                val model = CloudModel(app, fixture, transferHistory = history)
                try {
                    withTimeout(7_000) { model.observe { model.signedIn && !model.loading }.first { it } }
                    model.export(CloudFile("sample", "sample.bin", false, bytes = 16),
                        Uri.fromFile(File(app.filesDir, "sample.bin")))
                    assertEquals(0L, withTimeout(7_000) { updates.receive() })
                    val account = checkNotNull(model.transferSession())
                    assertTrue(model.setPlaybackTransferYield(account, true))
                    assertEquals(524_288L, withTimeout(3_000) { updates.receive() })
                    assertEquals(TransferStatus.Running, model.localTransfers.single().status)
                    assertTrue(model.setPlaybackTransferYield(account, false))
                    assertEquals(0L, withTimeout(3_000) { updates.receive() })
                    assertTrue(model.setPlaybackTransferYield(account, true))
                    assertEquals(524_288L, withTimeout(3_000) { updates.receive() })
                    model.pauseTransfer(model.localTransfers.single().id)
                    withTimeout(5_000) { model.observe { model.localTransfers.single().status }.first { it == TransferStatus.Paused } }
                    assertTrue(model.setPlaybackTransferYield(account, false))
                    assertEquals(TransferPauseReason.User, model.localTransfers.single().pauseReason)
                    assertFalse(model.setPlaybackTransferYield(account.copy(generation = "stale"), true))
                } finally {
                    stopped.countDown()
                    model.viewModelScope.cancel()
                }
            }
        }
    }

    @Test fun developmentCoreSupportsSpaceAndChangesLiveDownloadRate() {
        val expected = InstrumentationRegistry.getArguments().getString("coreActiveSha")
        assumeTrue(expected != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(expected, CoreRuntime.active.sha256)
        val api = CloudApi(context)
        assertTrue(api.supportsDriveSpace)
        assertTrue(api.supportsDownloadBodyRate)
        val names = listOf("PIKPAK_DRIVE_BASE_URL", "PIKPAK_AUTH_BASE_URL")
        val original = names.associateWith(Os::getenv)
        val directory = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "rate-native-").toFile()
        val media = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
        val destination = File(directory, "download")
        val scan = "rate-native-scan"
        val transfer = "rate-native-transfer"
        try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 8_000
                val host = "http://127.0.0.1:${server.localPort}"
                names.forEach { Os.setenv(it, host, true) }
                val session = File(directory, "session.json").apply {
                    writeText("""{"access_token":"test","refresh_token":"test","expires_at_unix":4102444800,"user_id":"fixture-rate-native"}""")
                }
                assertEquals(true, api.sessionCall("init", session, null, null))
                val file = JSONObject().put("id", "sample").put("name", "sample.bin").put("kind", "drive#file")
                    .put("parent_id", "").put("size", media.size.toString()).put("web_content_link", "$host/cdn")
                val snapshot = JSONObject().put("files", JSONArray(listOf(file))).put("sync_time", "2026-12-01T01:00:00Z")
                val fixture = FutureTask {
                    for ((path, body) in listOf("/drive/v1/files" to snapshot.toString().encodeToByteArray(),
                        "/drive/v1/files/sample" to file.toString().encodeToByteArray(), "/cdn" to media)) {
                        server.accept().use { socket ->
                            socket.soTimeout = 3_000
                            val input = socket.getInputStream().bufferedReader()
                            assertEquals(path, Uri.parse(host + input.readLine().split(" ")[1]).path)
                            while (!input.readLine().isNullOrEmpty()) Unit
                            socket.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                                    .encodeToByteArray())
                                write(body)
                            }
                        }
                    }
                }
                Thread(fixture, "rate-native-fixture").apply { isDaemon = true; start() }
                api.call("folder_stats_begin", "scan" to scan)
                api.call("folder_index_sync", "scan" to scan)
                val page = api.readDriveSpace("", DriveSpaceView.Largest, null, 0)
                assertEquals(DriveSpaceCoverage.Complete, page.coverage)
                assertEquals(media.size.toULong(), page.bytes)
                assertEquals("sample", page.rows.single().id)
                api.call("folder_stats_cancel", "scan" to scan)
                api.call("transfer_begin", "transfer" to transfer, "kind" to "download")
                fun limit(rate: Long) = api.call("transfer_body_rate", "transfer" to transfer, "bytes_per_second" to rate)
                fun bytes() = (api.call("transfer_progress", "transfer" to transfer) as JSONObject).getLong("bytes")
                limit(524_288)
                val download = FutureTask { api.call("download", "id" to "sample", "path" to destination.path, "transfer" to transfer) }
                Thread(download, "rate-native-download").apply { isDaemon = true; start() }
                val deadline = SystemClock.elapsedRealtime() + 3_000
                while (bytes() == 0L && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(15)
                val start = bytes()
                assertTrue(start > 0)
                SystemClock.sleep(900)
                val consumed = bytes() - start
                assertTrue("Rate window consumed $consumed bytes", consumed in 230_000L..540_000L)
                limit(0)
                assertEquals(media.size.toLong(), (download.get(5, TimeUnit.SECONDS) as Number).toLong())
                assertTrue(destination.readBytes().contentEquals(media))
                fixture.get(5, TimeUnit.SECONDS)
                android.util.Log.i("RateNativeTest", "Android 900 ms body window=$consumed bytes, unchanged CDN request")
            }
        } finally {
            runCatching { api.call("transfer_stop", "transfer" to transfer) }
            runCatching { api.call("transfer_end", "transfer" to transfer) }
            runCatching { api.call("folder_stats_cancel", "scan" to scan) }
            original.forEach { (name, value) -> if (value == null) Os.unsetenv(name) else Os.setenv(name, value, true) }
            try { api.call("init") } finally { directory.deleteRecursively() }
        }
    }

    @Test fun nativeRateChangesReachExistingAndNewChildControls() {
        val target = TransferControl()
        val child = target.child()
        val changes = mutableListOf<Long>()
        child.attachDownloadRate { changes.add(it) }
        target.setDownloadRate(524_288)
        val newChild = target.child()
        val newChanges = mutableListOf<Long>()
        newChild.attachDownloadRate { newChanges.add(it) }
        target.setDownloadRate(0)
        assertEquals(listOf(0L, 524_288L, 0L), changes)
        assertEquals(listOf(524_288L, 0L), newChanges)
    }
}
