package com.snaix.pikpak

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files

class AccountUpgradeDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as DroidApplication

    @Test fun migratesTheHistoricalInstallThroughNativeInitAndSwitchesBack() {
        requireUpgradeFixture()
        val directory = app.noBackupFilesDir
        val source = File(directory, AccountSessions.LEGACY_SESSION)
        val original = source.readBytes()
        assertEquals(A, JSONObject(original.toString(Charsets.UTF_8)).getString("user_id"))
        assertFalse(File(directory, "accounts-v1.json").exists())
        assertNull(app.activeCloudModel)
        val history = TransferHistory(app)
        assertEquals(TransferHistory.accountScope(A_EMAIL), history.verifiedAccountScope())
        assertEquals(listOf("historical-a"), history.load().map(LocalTransfer::id))
        val api = CloudApi(app, app.accounts)
        val core: AccountCore = { operation, path, email, _ ->
            if (operation == "login") {
                // Supply a synthetic second session. Native init and owner queries still run in the bundled Core.
                check(email == B_EMAIL)
                path.writeText(session(B))
                check(api.sessionCall("init", path, null, null) == true)
                null
            } else {
                check(operation in setOf("init", "playback_owner"))
                api.sessionCall(operation, path, null, null)
            }
        }
        val a = checkNotNull(app.accounts.restore(history, core))
        assertFalse(source.exists())
        assertArrayEquals(original, storedSession(a.account).readBytes())
        assertEquals(A, api.boundTo(a).call("playback_owner"))
        val b = app.accounts.login(B_EMAIL, "fixture-password", history, core)
        assertEquals(B, api.boundTo(b).call("playback_owner"))
        assertTrue(history.load().isEmpty())
        history.save(listOf(LocalTransfer("fixture-b", TaskTab.Download, "B file", 2L, TransferProgress(), TransferStatus.Completed)))
        DeviceSignInStore.forAccount(app, a.account).save(A_EMAIL, "fixture-legacy-password")
        DeviceSignInStore.forAccount(app, b.account).save(B_EMAIL, "fixture-b-password")
        val returned = app.accounts.select(a.account.id, history, core)
        assertEquals(A, api.boundTo(returned).call("playback_owner"))
        assertNotEquals(a.generation, returned.generation)
        assertTrue(runCatching { api.boundTo(a).call("playback_owner") }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("historical-a"), history.load().map(LocalTransfer::id))
        val target = storedSession(b.account)
        val held = File(target.parentFile, "session.qa-held")
        Files.move(target.toPath(), held.toPath())
        try {
            val failure = runCatching { app.accounts.select(b.account.id, history, core) }.exceptionOrNull()
            assertEquals("auth", (failure as? CloudError)?.code)
            val recovered = checkNotNull(app.accounts.current.value)
            assertEquals(a.account.id, recovered.account.id)
            assertEquals(A, api.boundTo(recovered).call("playback_owner"))
        } finally {
            Files.move(held.toPath(), target.toPath())
        }
        checkpoint("historicalBytesRetained=true legacyScopeRetained=true nativeAtoBtoA=true missingSessionRollback=true")
    }

    @Test fun restartedWorkspaceRejectsOldNotificationAndSignsOutOnlyTheSelectedAccount() {
        requireUpgradeFixture()
        assertNull(app.activeCloudModel)
        val profiles = app.accounts.profiles()
        val a = profiles.single { it.coreOwner == A }
        val b = profiles.single { it.coreOwner == B }
        assertEquals(a.id, app.accounts.selectedProfile()?.id)
        val accountCache = DrawerAccountCache(app)
        val searchCache = DriveSearchCache(app)
        for ((profile, label) in listOf(a to A, b to B)) {
            accountCache.save(profile.dataScope, DrawerAccountData.from(JSONObject().put("user", JSONObject().put("name", label))))
            val row = JSONObject().put("id", label).put("name", "$label.txt").put("kind", "drive#file")
            assertTrue(searchCache.write(profile.dataScope, JSONArray().put(row), 42, DriveSearchCache.cleared.value) {})
        }
        assertEquals(A, accountCache.load(a.dataScope)?.displayName)
        assertEquals(B, accountCache.load(b.dataScope)?.displayName)
        val prefs = app.appearancePreferences()
        val updateSetting = prefs.getBoolean(AUTO_APP_UPDATE_CHECK, AUTO_APP_UPDATE_DEFAULT)
            .takeIf { prefs.contains(AUTO_APP_UPDATE_CHECK) }
        check(prefs.edit().putBoolean(AUTO_APP_UPDATE_CHECK, false).commit())
        try {
            withLocalDrive {
                launchFixtureActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)).use { screen ->
                    await(screen, "restarted account A") {
                        model.signedIn && model.accountSession()?.account?.id == a.id && model.entries.any { it.id == A }
                    }
                    val previous = checkNotNull(app.accounts.current.value)
                    val stale = notice(previous)
                    screen.onActivity { it.model.switchAccount(b.id) }
                    await(screen, "account B listing") {
                        model.signedIn && model.accountSession()?.account?.id == b.id && model.entries.any { it.id == B }
                    }
                    assertEquals(listOf("fixture-b"), TransferHistory(app).load().map(LocalTransfer::id))
                    send(screen, stale)
                    await(screen, "stale notification delivered to B") {
                        intent.getStringExtra(TransferService.ACCOUNT_GENERATION) == previous.generation
                    }
                    screen.onActivity { assertEquals(Page.Files, it.model.page) }
                    screen.onActivity { it.model.switchAccount(a.id) }
                    await(screen, "return to account A") {
                        model.signedIn && model.accountSession()?.account?.id == a.id && model.entries.any { it.id == A }
                    }
                    val returned = checkNotNull(app.accounts.current.value)
                    val fresh = notice(returned)
                    assertNotEquals(stale, fresh)
                    send(screen, stale)
                    screen.onActivity { assertEquals(Page.Files, it.model.page) }
                    send(screen, fresh)
                    await(screen, "fresh notification opens A task") { model.page == Page.Tasks && model.taskTab == TaskTab.Download }
                    screen.onActivity { it.model.logout() }
                    await(screen, "A signs out") { !model.signedIn && model.busy == null && model.accountProfiles.size == 1 }
                    assertFalse(storedSession(a).exists())
                    assertFalse(DeviceSignInStore.forAccount(app, a).hasSavedPassword())
                    assertTrue(storedSession(b).isFile)
                    assertTrue(DeviceSignInStore.forAccount(app, b).hasSavedPassword())
                    assertNull(accountCache.load(a.dataScope))
                    assertNull(searchCache.visitRows(a.dataScope, {}) {})
                    assertEquals(B, accountCache.load(b.dataScope)?.displayName)
                    assertEquals(42L, searchCache.visitRows(b.dataScope, {}) { assertEquals(B, it.getString("id")) })
                    screen.onActivity { it.model.switchAccount(b.id) }
                    await(screen, "B still works after A signs out") {
                        model.signedIn && model.accountSession()?.account?.id == b.id && model.entries.any { it.id == B }
                    }
                    assertEquals(listOf("fixture-b"), TransferHistory(app).load().map(LocalTransfer::id))
                    checkpoint("restartedAccount=true staleNotificationRejected=true newNotificationAccepted=true selectedSignOutOnly=true")
                }
            }
        } finally {
            val edit = prefs.edit()
            if (updateSetting == null) edit.remove(AUTO_APP_UPDATE_CHECK) else edit.putBoolean(AUTO_APP_UPDATE_CHECK, updateSetting)
            edit.commit()
        }
    }

    @Test fun cleansOnlyKnownUpgradeFixtureFiles() {
        requireUpgradeFixture()
        val aScope = TransferHistory.accountScope(A_EMAIL)
        val profiles = app.accounts.profiles()
        assertTrue(profiles.all { it.coreOwner == A || it.coreOwner == B || it.legacy && it.dataScope == aScope })
        DeviceSignInStore(app).clear()
        profiles.forEach { DeviceSignInStore.forAccount(app, it).clear() }
        for (scope in (profiles.map(AccountProfile::dataScope) + aScope).distinct()) {
            DrawerAccountCache(app).clear(scope)
            DriveSearchCache(app).clear(scope)
            for (kind in listOf("files", "favorites")) {
                val file = File(app.cacheDir, "drive-listings-v1/${digestKey(scope, kind, "")}.jsonl")
                android.util.AtomicFile(file).delete()
            }
        }
        val directory = app.noBackupFilesDir
        android.util.AtomicFile(File(directory, "accounts-v1.json")).delete()
        File(directory, "pikpak-accounts").deleteRecursively()
        File(directory, AccountSessions.LEGACY_SESSION).delete()
        File(directory, "remembered-sign-in-v1.lock").delete()
        profiles.forEach { File(directory, "remembered-sign-in-${it.id}.lock").delete() }
        app.deleteSharedPreferences("local_transfers")
        File(directory, FIXTURE_MARKER).delete()
    }

    private fun requireUpgradeFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("accountUpgradeFixture") == "true")
        assertEquals("com.snaix.pikpak.qa.upgrade", app.packageName)
        assertTrue(File(app.noBackupFilesDir, FIXTURE_MARKER).isFile)
    }

    private fun notice(stamp: AccountSession): PendingIntent = checkNotNull(
        TransferRef(TaskTab.Download, "historical-a", stamp.account.dataScope, stamp.generation)
            .notification(app, TransferNotice("QA transfer", "fixture", null)).contentIntent,
    )

    private fun send(screen: FixtureActivity<MainActivity>, pending: PendingIntent) = screen.onActivity {
        val display = it.window.decorView.display.displayId
        assertTrue(display > 0)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()
        pending.send(it, 0, null, null, null, null, options)
    }

    private fun await(screen: FixtureActivity<MainActivity>, description: String, check: MainActivity.() -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + 12_000
        do {
            if (screen.onActivity(check)) return
            SystemClock.sleep(35)
        } while (SystemClock.elapsedRealtime() < limit)
        error("Timed out waiting for $description")
    }

    private fun storedSession(profile: AccountProfile) = File(app.noBackupFilesDir, "pikpak-accounts/${profile.id}/session.json")

    private fun session(owner: String) = JSONObject().put("user_id", owner).put("access_token", owner)
        .put("refresh_token", "fixture-refresh").put("expires_at_unix", 4102444800L).toString()

    private fun checkpoint(result: String) = instrumentation.sendStatus(2, Bundle().apply {
        putString("accountUpgrade", "pid=${Process.myPid()} $result")
    })

    private fun withLocalDrive(action: () -> Unit) {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val keys = listOf("PIKPAK_DRIVE_BASE_URL", "PIKPAK_AUTH_BASE_URL")
            val previous = keys.associateWith(Os::getenv)
            keys.forEach { Os.setenv(it, "http://127.0.0.1:${server.localPort}", true) }
            val worker = Thread({
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    socket.use {
                        runCatching {
                            it.soTimeout = 2_000
                            val reader = it.getInputStream().bufferedReader()
                            val route = reader.readLine().orEmpty()
                            val headers = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
                            val owner = listOf(A, B).firstOrNull { candidate ->
                                headers.any { header -> header.equals("authorization: Bearer $candidate", ignoreCase = true) }
                            }
                            val rows = JSONArray()
                            if (route.startsWith("GET /drive/v1/files") && owner != null) {
                                rows.put(JSONObject().put("id", owner).put("name", "$owner.txt").put("kind", "drive#file"))
                            }
                            val body = JSONObject().put("files", rows).put("next_page_token", "").toString().encodeToByteArray()
                            it.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").encodeToByteArray())
                            it.getOutputStream().write(body)
                        }
                    }
                }
            }, "accounts-loopback").apply { isDaemon = true; start() }
            try {
                action()
            } finally {
                server.close()
                worker.join(3_000)
                previous.forEach { (key, value) -> if (value == null) Os.unsetenv(key) else Os.setenv(key, value, true) }
            }
        }
    }

    private companion object {
        const val A = "qa-upgrade-a"
        const val B = "qa-upgrade-b"
        const val A_EMAIL = "qa-upgrade-a@example.test"
        const val B_EMAIL = "qa-upgrade-b@example.test"
        const val FIXTURE_MARKER = "qa-02c-historical-fixture"
    }
}
