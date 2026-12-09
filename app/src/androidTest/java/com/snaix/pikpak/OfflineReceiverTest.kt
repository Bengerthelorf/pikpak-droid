package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.allViews
import androidx.lifecycle.viewModelScope
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.UUID

class OfflineReceiverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val document = Uri.parse("content://offline.fixture/document/local")
    private val tree = Uri.parse("content://offline.fixture/tree/folder")
    private val media = CloudFile("clip", "clip.mp4", folder = false, bytes = 8)

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun offlineLibraryRejectsASelectionRevokedAfterTheMenuOpens() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val test = instrument.context
        val authority = "${test.packageName}.share-backup-fixture"
        val folder = DocumentsContract.buildTreeDocumentUri(authority, "offline-followup-${UUID.randomUUID()}")
        val chosen = DocumentsContract.buildDocumentUriUsingTree(folder, "offline-clip")
        val controller = Uri.parse("content://$authority.control")
        val resolver = context.contentResolver
        WorkspaceFixtureApplication(context).use { fixture ->
            val history = TransferHistory(fixture).apply { authenticate("offline-menu@example.invalid") {} }
            val owner = checkNotNull(history.verifiedAccountScope())
            val downloads = DurableDownloads(fixture)
            try {
                resolver.call(controller, "grantOfflineDestination", folder.toString(), Bundle.EMPTY)
                val bytes = checkNotNull(resolver.openInputStream(chosen)).use { it.readBytes() }.size.toLong()
                val file = CloudFile("offline-clip", "QA offline menu.mp4", false, bytes = bytes)
                val transfer = checkNotNull(downloads.create(owner, listOf(file), folder, tree = true))
                val journal = TreeDownloadJournal(File(downloads.staging(transfer), "items"))
                journal.write(journal.item("folder", 0), TreeDownloadJournal.Entry(TreeDownloadJournal.Phase.Completed,
                    chosen, bytes, file.id, file.name))
                downloads.finished(transfer)
                downloads.release(transfer, keep = true)
                val gateway = object : Gateway {
                    override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
                        "init" -> true
                        "account" -> JSONObject()
                        "files", "starred" -> JSONArray()
                        else -> null
                    }
                }
                assertFalse("QA application lock must be open", context.appPrivacy?.state?.value?.locked == true)
                launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                    val (model, actions) = screen.onActivity { activity ->
                        val model = CloudModel(fixture, gateway, transferHistory = history)
                        model to CloudActions(activity, model)
                    }
                    try {
                        awaitMenu(screen, "fixture account ready") { model.playbackAccess() != null }
                        screen.onActivity { actions.offlineLibrary() }
                        awaitMenu(screen, "saved offline file is displayed") { offlineMenu(it, file.name) != null }
                        resolver.call(controller, "revokeOfflineDestination", folder.toString(), Bundle.EMPTY)
                        screen.onActivity {
                            val menu = checkNotNull(offlineMenu(it, file.name))
                            assertTrue(menu.performItemClick(menu.getChildAt(0), 0, menu.getItemIdAtPosition(0)))
                        }
                        awaitMenu(screen, "revoked selection is explained by the offline library") { activity ->
                            menuWindows(activity).flatMap { it.allViews }.filterIsInstance<TextView>().any {
                                it.isShown && it.text.toString() == activity.getString(R.string.offline_access_lost)
                            }
                        }
                        instrument.sendStatus(2, Bundle().apply {
                            putString("offlineMenuEvidence", "saved single fixture opened the offline menu; " +
                                "revocation before selection produced the lost-access message")
                        })
                    } finally {
                        screen.onActivity {
                            actions.dismissDialogs()
                            model.viewModelScope.cancel()
                        }
                    }
                }
            } finally {
                downloads.discardOwner(owner)
                resolver.call(controller, "revokeOfflineDestination", folder.toString(), Bundle.EMPTY)
                assertFalse(resolver.persistedUriPermissions.any { it.uri == folder })
            }
        }
    }

    private fun menuWindows(activity: SettingsActivity) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.display == activity.window.decorView.display }

    private fun offlineMenu(activity: SettingsActivity, file: String) =
        menuWindows(activity).flatMap { it.allViews }.filterIsInstance<ListView>().lastOrNull {
            it.id == R.id.cloud_sheet_actions && it.isShown && it.count == 1 &&
                (it.adapter.getItem(0) as? Choice)?.title == file
        }

    private fun awaitMenu(screen: FixtureActivity<SettingsActivity>, step: String, check: (SettingsActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 8_000
        do {
            if (screen.onActivity(check)) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < end)
        error(step)
    }

    @Test fun androidOfflineReadGrantAndReceiptSurviveProcessDeathThenRevocation() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("followupPhase")
        assumeTrue(phase == "seed" || phase == "reopen")
        val nonce = checkNotNull(args.getString("followupNonce"))
        check(UUID.fromString(nonce).toString() == nonce)
        val testing = InstrumentationRegistry.getInstrumentation().context
        val authority = "${testing.packageName}.share-backup-fixture"
        val folder = DocumentsContract.buildTreeDocumentUri(authority, "offline-followup-$nonce")
        val document = DocumentsContract.buildDocumentUriUsingTree(folder, "offline-clip")
        val controller = Uri.parse("content://$authority.control")
        val sample = testing.resources.getIdentifier("native_playback", "raw", testing.packageName)
        val original = testing.resources.openRawResource(sample).use { it.readBytes() }
        val owner = "offline-followup-owner"
        val fixture = WorkspaceFixtureApplication(context, File(context.cacheDir, "qa-offline-followup-$nonce"))
        val journal = DurableDownloads(fixture)
        val marker = File(fixture.noBackupFilesDir, "offline-pid")
        var retained = false
        try {
            if (phase == "seed") {
                context.contentResolver.call(controller, "grantOfflineDestination", folder.toString(), Bundle.EMPTY)
                assertTrue(context.contentResolver.openInputStream(document)?.use { it.readBytes() }?.contentEquals(original) == true)
                val file = CloudFile("offline-clip", "fixture.mp4", false, bytes = original.size.toLong())
                val transfer = checkNotNull(journal.create(owner, listOf(file), folder, tree = true))
                val item = TreeDownloadJournal(File(journal.staging(transfer), "items"))
                item.write(item.item("folder", 0), TreeDownloadJournal.Entry(TreeDownloadJournal.Phase.Completed,
                    document, original.size.toLong(), file.id, file.name))
                journal.finished(transfer)
                journal.release(transfer, keep = true)
                assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == folder && it.isReadPermission })
                assertTrue(journal.offlineCandidates(owner).single().hasGrant)
                marker.writeText(Process.myPid().toString())
                retained = true
            } else {
                assertNotEquals(marker.readText().toInt(), Process.myPid())
                val found = journal.offlineCandidates(owner).single()
                assertEquals(document, found.uri)
                assertTrue(found.hasGrant)
                assertTrue(context.contentResolver.openInputStream(found.uri)?.use { it.readBytes() }?.contentEquals(original) == true)
                assertTrue(journal.offlineCandidates("other").isEmpty())
                context.contentResolver.call(controller, "revokeOfflineDestination", folder.toString(), Bundle.EMPTY)
                assertFalse(journal.offlineCandidates(owner).single().hasGrant)
                assertFalse(runCatching { context.contentResolver.openInputStream(document)?.use { it.read() } != null }.getOrDefault(false))
            }
        } finally {
            if (!retained) {
                journal.discardOwner(owner)
                context.contentResolver.call(controller, "revokeOfflineDestination", folder.toString(), Bundle.EMPTY)
                fixture.close()
            }
        }
    }

    @Test fun onlyConfirmedOutputsWithOwnGrantSurviveAndSupersededReceiptsDoNotReappear() {
        val root = File(context.cacheDir, "offline-receipt-test").apply { mkdirs() }
        val grants = FixtureGrants()
        try {
            val first = DurableDownloads(root, grants)
            val pending = checkNotNull(first.create("a", media, document))
            assertEquals(3, grants.persisted(document))
            assertTrue(first.offlineCandidates("a").isEmpty())
            first.beginWriting(pending)
            first.finished(pending, 8)
            first.release(pending, keep = true)

            val reopened = DurableDownloads(root, grants)
            reopened.recover("a")
            assertEquals(1, grants.persisted(document))
            assertEquals("clip", reopened.offlineCandidates("a").single().fileId)
            assertTrue(reopened.offlineCandidates("a").single().hasGrant)
            assertTrue(reopened.offlineCandidates("b").isEmpty())
            grants.release(document, 1)
            assertFalse(reopened.offlineCandidates("a").single().hasGrant)

            grants.allowRead = false
            val replacement = checkNotNull(reopened.create("b", media.copy(id = "replacement"), document))
            reopened.beginWriting(replacement)
            reopened.finished(replacement, 8)
            reopened.release(replacement, keep = true)
            assertTrue(reopened.offlineCandidates("a").isEmpty())
            assertFalse(reopened.offlineCandidates("b").single().hasGrant)
            reopened.discardOwner("b")
            assertEquals(0, grants.persisted(document))
            assertTrue(reopened.offlineCandidates("a").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun treeReceiptsStayInTheirGrantAndKeepAlreadyGrantedRead() {
        val root = File(context.cacheDir, "offline-tree-test").apply { mkdirs() }
        val grants = FixtureGrants().apply { take(tree, 1) }
        val own = Uri.parse("content://offline.fixture/tree/folder/document/local")
        val other = Uri.parse("content://offline.fixture/tree/other/document/local")
        try {
            val downloads = DurableDownloads(root, grants)
            val record = checkNotNull(downloads.create("a", listOf(media), tree, tree = true))
            val checkpoint = TreeDownloadJournal(File(downloads.staging(record), "items"))
            checkpoint.write(checkpoint.item("folder", 0),
                TreeDownloadJournal.Entry(TreeDownloadJournal.Phase.Completed, own, 8, "clip", "clip.mp4"))
            checkpoint.write(checkpoint.item("folder", 1),
                TreeDownloadJournal.Entry(TreeDownloadJournal.Phase.Completed, other, 8, "clip2", "clip2.mp4"))
            assertTrue(downloads.offlineCandidates("a").isEmpty())
            downloads.finished(record)
            downloads.release(record, keep = true)
            assertEquals(listOf(own), downloads.offlineCandidates("a").map { it.uri })
            assertEquals(1, grants.persisted(tree))
            downloads.discardOwner("a")
            assertEquals("A pre-existing grant belongs to its original holder", 1, grants.persisted(tree))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun restoredAccountCanReadItsOfflineReceiptsWhenTheGatewayIsUnavailable() = runBlocking {
        WorkspaceFixtureApplication(context).use { fixture ->
            val history = TransferHistory(fixture)
            history.authenticate("offline-receipt@example.invalid") { }
            val owner = checkNotNull(history.verifiedAccountScope())
            val grants = FixtureGrants()
            val downloads = DurableDownloads(File(fixture.noBackupFilesDir, "resumable-downloads"), grants)
            val ungranted = Uri.parse("content://com.android.externalstorage.documents/document/primary%3APikPakOfflineFixture.mp4")
            val finished = checkNotNull(downloads.create(owner, media, ungranted))
            downloads.finished(finished, 8)
            downloads.release(finished, keep = true)
            val model = withContext(Dispatchers.Main) {
                CloudModel(fixture, object : Gateway {
                    override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                        if (operation == "init") return true
                        throw CloudError("network", "Fixture gateway unavailable")
                    }
                }, transferHistory = history)
            }
            try {
                withTimeout(10_000) { model.observe { model.signedIn }.first { it } }
                withContext(Dispatchers.Main) {
                    val access = checkNotNull(model.playbackAccess())
                    assertEquals(owner, access.owner)
                    val receipt = model.offlineDownloads(access).single()
                    assertEquals(ungranted, receipt.uri)
                    assertFalse(receipt.hasGrant)
                    assertFalse(receipt.canOpen(fixture.contentResolver))
                }
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }
    }

    @Test fun receiverHasOneCheckpointWriterAndDisconnectReturnsTheLastPosition() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val positions = OfflinePositions(fixture, "a")
            positions.write("clip", 2_000, ended = false)
            assertEquals(2_000L, OfflinePositions(fixture, "a").read("clip"))
            assertEquals(0L, OfflinePositions(fixture, "b").read("clip"))

            val progress = PlaybackEndpoint("a", "clip", positions.read("clip"))
            fun save(value: Long) = positions.write("clip", value, ended = false)
            val local = checkNotNull(progress.handset())
            val failed = checkNotNull(progress.offer(local, "receiver"))
            progress.cancel(failed)
            assertNull(progress.accept(failed, "receiver", handsetPaused = true))
            val offer = checkNotNull(progress.offer(local, "receiver"))
            assertNull(progress.accept(offer, "other receiver", handsetPaused = true))
            assertNull(progress.accept(offer, "receiver", handsetPaused = false))
            assertTrue(progress.checkpoint(local, 2_400, ::save))
            val remote = checkNotNull(progress.accept(offer, "receiver", handsetPaused = true))
            assertFalse(progress.checkpoint(local, 90_000, ::save))
            assertTrue(progress.checkpoint(remote, 9_001, ::save))
            val resume = checkNotNull(progress.disconnect(remote))
            assertEquals(9_001L, resume.positionMs)
            assertFalse(progress.checkpoint(remote, 90_000, ::save))
            assertTrue(progress.checkpoint(resume.lease, 9_300, ::save))
            progress.revoke()
            assertFalse(progress.checkpoint(resume.lease, 90_000, ::save))
            val reopened = PlaybackEndpoint("a", "clip", 9_300)
            assertFalse(reopened.checkpoint(local, 90_000, ::save))
            assertEquals(9_300L, OfflinePositions(fixture, "a").read("clip"))
        }
    }

    @Test fun loopbackDiscoveryAndTransportUseOnlyTheSelectedReceiver() {
        val ip = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) as Inet4Address
        val pool = Executors.newFixedThreadPool(2)
        try {
            ServerSocket(0, 4, ip).use { http ->
                DatagramSocket(InetSocketAddress(ip, 0)).use { ssdp ->
                    val base = "http://127.0.0.1:${http.localPort}"
                    val actions = listOf("SetAVTransportURI", "Play", "Pause", "Seek", "GetPositionInfo", "Stop")
                    val browse = pool.submit {
                        ssdp.soTimeout = 5_000
                        val packet = DatagramPacket(ByteArray(2048), 2048)
                        ssdp.receive(packet)
                        assertTrue(packet.data.decodeToString(0, packet.length).startsWith("M-SEARCH * HTTP/1.1"))
                        for (address in listOf("http://127.0.0.2:${http.localPort}", base)) {
                            val reply = ("HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
                                "LOCATION: $address/desc.xml\r\n\r\n").toByteArray()
                            ssdp.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                        }
                    }
                    val receiver = pool.submit {
                        http.soTimeout = 8_000
                        val description = "<root><device><serviceList><service>" +
                            "<serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>" +
                            "<controlURL>/control</controlURL></service></serviceList></device></root>"
                        http.accept().use {
                            it.soTimeout = 4_000
                            assertEquals("GET /desc.xml HTTP/1.1", it.getInputStream().bufferedReader().readLine())
                            it.getOutputStream().write(response(description))
                        }
                        actions.forEach { action ->
                            http.accept().use {
                                it.soTimeout = 4_000
                                val input = it.getInputStream().bufferedReader()
                                assertEquals("POST /control HTTP/1.1", input.readLine())
                                val headers = generateSequence { input.readLine()?.takeIf(String::isNotBlank) }.toList()
                                assertTrue(headers.any { line -> line.startsWith("SOAPAction:") && line.endsWith("#$action\"") })
                                val size = headers.single { line -> line.startsWith("Content-Length:") }.substringAfter(':').trim().toInt()
                                val request = CharArray(size)
                                var offset = 0
                                while (offset < size) {
                                    val count = input.read(request, offset, size - offset)
                                    check(count > 0)
                                    offset += count
                                }
                                val body = String(request)
                                if (action == "SetAVTransportURI") assertTrue(body.contains("<CurrentURI>$base/sample.mp4</CurrentURI>"))
                                if (action == "Seek") assertTrue(body.contains("<Target>00:00:09</Target>"))
                                val payload = if (action == "GetPositionInfo") "<result><RelTime>00:00:09.20</RelTime></result>" else "<result/>"
                                it.getOutputStream().write(response(payload))
                            }
                        }
                    }
                    val candidate = DlnaTransport.discover(ip, InetSocketAddress(ip, ssdp.localPort)).single()
                    assertEquals(URI("$base/desc.xml"), candidate.description)
                    val transport = DlnaTransport.connect(candidate)
                    assertTrue(runCatching { transport.load(URI("$base/sample.mp4?private=fixture"), ip) }.isFailure)
                    assertTrue(runCatching { transport.load(URI("https://example.invalid/media"), ip) }.isFailure)
                    transport.load(URI("$base/sample.mp4"), ip)
                    transport.play()
                    transport.pause()
                    transport.seek(9_200)
                    assertEquals(9_200L, transport.positionMs())
                    transport.stop()
                    browse.get(5, TimeUnit.SECONDS)
                    receiver.get(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun response(body: String) =
        "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray()

    private class FixtureGrants : DownloadWriteGrants {
        private val flags = mutableMapOf<Uri, Int>()
        var allowRead = true
        override fun isDocument(uri: Uri) = uri.path?.startsWith("/document/") == true &&
            uri.authority in setOf("offline.fixture", "com.android.externalstorage.documents")
        override fun isTree(uri: Uri) = uri.authority == "offline.fixture" && uri.path?.startsWith("/tree/") == true
        override fun hasWrite(uri: Uri) = persisted(uri) and 2 != 0
        override fun takeWrite(uri: Uri) = take(uri, 2)
        override fun releaseWrite(uri: Uri) = release(uri, 2)
        override fun persisted(uri: Uri) = flags[uri] ?: 0
        override fun take(uri: Uri, flags: Int) {
            if (!allowRead && flags and 1 != 0) throw SecurityException("Read revoked")
            this.flags[uri] = persisted(uri) or flags
        }
        override fun release(uri: Uri, flags: Int) { this.flags[uri] = persisted(uri) and flags.inv() }
    }
}
