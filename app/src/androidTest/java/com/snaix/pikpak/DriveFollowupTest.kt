package com.snaix.pikpak

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.allViews
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class DriveFollowupTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val target = instrument.targetContext

    @Test fun renderedWorkspaceRestoresScrollAcrossAndroidProcesses() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("followupPhase")
        assumeTrue(phase == "seed" || phase == "reopen")
        val nonce = checkNotNull(args.getString("followupNonce"))
        check(UUID.fromString(nonce).toString() == nonce)
        val fixture = WorkspaceFixtureApplication(target, File(target.cacheDir, "qa-drive-followup-$nonce"))
        val marker = File(fixture.noBackupFilesDir, "workspace-pid")
        try {
            workspace(fixture, DirectoryFixture()) { screen, model, actions, view ->
                wait(screen, "drive listing") { model.signedIn && model.hasDriveListing && !model.loading }
                if (phase == "seed") {
                    screen.onActivity {
                        model.openFolder(model.entries.single { it.id == "A" })
                    }
                    wait(screen, "A rows") {
                        model.folder.id == "A" && model.entries.size == 120 &&
                            actions.captureWorkspaceAnchor()?.fileId?.startsWith("A-") == true
                    }
                    screen.onActivity {
                        (checkNotNull(rows(it)).layoutManager as LinearLayoutManager).scrollToPositionWithOffset(18, -5)
                    }
                    wait(screen, "visible A anchor") { actions.captureWorkspaceAnchor()?.position == 18 }
                    val anchorA = screen.onActivity { checkNotNull(actions.captureWorkspaceAnchor()) }
                    screen.onActivity { actions.workspaceTabs() }
                    click(screen, appString(R.string.workspace_tab_new))
                    wait(screen, "two workspaces") { model.driveWorkspaces.tabs.size == 2 }
                    screen.onActivity { assertTrue(model.back()) }
                    wait(screen, "workspace root") { model.folder.id.isEmpty() && model.entries.any { it.id == "B" } }
                    screen.onActivity { model.openFolder(model.entries.single { it.id == "B" }) }
                    wait(screen, "B rows") {
                        model.folder.id == "B" && model.entries.size == 120 &&
                            actions.captureWorkspaceAnchor()?.fileId?.startsWith("B-") == true
                    }
                    screen.onActivity {
                        (checkNotNull(rows(it)).layoutManager as LinearLayoutManager).scrollToPositionWithOffset(39, -9)
                    }
                    wait(screen, "visible B anchor") { actions.captureWorkspaceAnchor()?.position == 39 }
                    val anchorB = screen.onActivity {
                        view.saveActiveWorkspaceAnchor()
                        checkNotNull(actions.captureWorkspaceAnchor()).also {
                            assertEquals("saved B anchor", it, model.workspaceAnchor(model.location))
                        }
                    }
                    marker.writeText("${Process.myPid()}\n${anchorA.fileId}\n${anchorA.offset}\n${anchorB.fileId}\n${anchorB.offset}\n")
                    instrument.sendStatus(2, Bundle().apply {
                        putString("workspaceSeed", "PID ${Process.myPid()}; A=$anchorA; B=$anchorB")
                    })
                } else {
                    val previous = marker.readLines()
                    assertNotEquals(previous[0].toInt(), Process.myPid())
                    assertRestoredAnchor(screen, model, actions, "B", previous[3], previous[4].toInt())
                    screen.onActivity { actions.workspaceTabs() }
                    click(screen, "Folder A")
                    assertRestoredAnchor(screen, model, actions, "A", previous[1], previous[2].toInt())
                    instrument.sendStatus(2, Bundle().apply {
                        putString("workspaceEvidence", "PID ${previous[0]}→${Process.myPid()}; A=${previous[1]} @ ${previous[2]} px; B=${previous[3]} @ ${previous[4]} px")
                    })
                }
            }
        } finally { if (phase == "reopen") fixture.close() }
    }

    @Test fun spaceSheetShowsTheNativeIndexTreeTotalsAndCoverage() {
        val expected = InstrumentationRegistry.getArguments().getString("coreActiveSha")
        assumeTrue(expected != null)
        assertEquals(expected, CoreRuntime.active.sha256)
        val native = CloudApi(target)
        assertTrue(native.supportsDriveSpace)
        val original = listOf("PIKPAK_DRIVE_BASE_URL", "PIKPAK_AUTH_BASE_URL").associateWith(Os::getenv)
        WorkspaceFixtureApplication(target).use { fixture ->
            val scan = "qa-space-ui-followup"
            try {
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    server.soTimeout = 8_000
                    val host = "http://127.0.0.1:${server.localPort}"
                    original.keys.forEach { Os.setenv(it, host, true) }
                    val session = File(fixture.noBackupFilesDir, "space-ui-session.json")
                    session.writeText("""{"access_token":"test","refresh_token":"test","expires_at_unix":4102444800,"user_id":"fixture-space-ui-followup"}""")
                    assertEquals(true, native.sessionCall("init", session, null, null))
                    val index = JSONObject().put("sync_time", "2026-12-01T01:00:00Z").put("files", JSONArray(listOf(
                        folder("A"), folder("B"), file("large", "A", "Synthetic largest", 16384),
                        file("small", "", "Synthetic small", 2048),
                    )))
                    val response = FutureTask {
                        server.accept().use { client ->
                            client.soTimeout = 3_000
                            val request = client.getInputStream().bufferedReader()
                            assertEquals("/drive/v1/files", android.net.Uri.parse(host + request.readLine().split(" ")[1]).path)
                            while (!request.readLine().isNullOrEmpty()) Unit
                            val body = index.toString().encodeToByteArray()
                            client.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".encodeToByteArray())
                                write(body)
                            }
                        }
                    }
                    Thread(response, "qa-space-index").apply { isDaemon = true; start() }
                    native.call("folder_stats_begin", "scan" to scan)
                    native.call("folder_index_sync", "scan" to scan)
                    response.get(5, TimeUnit.SECONDS)
                }
                val root = native.readDriveSpace("", DriveSpaceView.Tree, null, 0)
                assertEquals(DriveSpaceCoverage.Complete, root.coverage)
                assertEquals(18432UL, root.bytes)
                workspace(fixture, DirectoryFixture(native)) { screen, model, actions, _ ->
                    wait(screen, "indexed fixture ready") { model.signedIn && model.hasDriveListing && !model.loading }
                    screen.onActivity { actions.driveSpace.open() }
                    see(screen, appString(R.string.space_covered))
                    see(screen, readableBytes(18432UL))
                    click(screen, "Folder A")
                    see(screen, readableBytes(16384UL))
                    see(screen, "Synthetic largest")
                    click(screen, appString(R.string.space_parent))
                    click(screen, appString(R.string.space_largest))
                    see(screen, "Synthetic largest")
                    see(screen, "Synthetic small")
                    click(screen, appString(R.string.space_empty_folders))
                    see(screen, "Folder B")
                    screen.onActivity {
                        actions.dismissDialogs()
                        model.openFolder(model.entries.single { it.id == "ghost" })
                    }
                    wait(screen, "folder outside the index") { model.folder.id == "ghost" && !model.loading }
                    screen.onActivity { actions.driveSpace.open() }
                    see(screen, appString(R.string.space_unknown))
                    screen.onActivity {
                        assertFalse(hasText(it, appString(R.string.space_covered)))
                        actions.dismissDialogs()
                    }
                }
            } finally {
                runCatching { native.call("folder_stats_cancel", "scan" to scan) }
                original.forEach { (name, value) -> if (value == null) Os.unsetenv(name) else Os.setenv(name, value, true) }
                // Close the isolated native session without reopening the QA application's account.
                native.sessionCall("init", File(fixture.noBackupFilesDir, "absent-session.json"), null, null)
            }
        }
    }

    private fun workspace(fixture: WorkspaceFixtureApplication, gateway: Gateway,
                          test: (FixtureActivity<SettingsActivity>, CloudModel, CloudActions, WorkspaceView) -> Unit) {
        fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
        val history = TransferHistory(fixture)
        history.authenticate("drive-followup@example.invalid") {}
        launchFixtureActivity(SettingsActivity::class.java, Intent(target, SettingsActivity::class.java)).use { screen ->
            val (model, actions, view) = screen.onActivity { activity ->
                val model = CloudModel(fixture, gateway, transferHistory = history)
                val actions = CloudActions(activity, model)
                val view = WorkspaceView(activity, model, actions)
                activity.setContentView(view.root)
                Triple(model, actions, view)
            }
            try { test(screen, model, actions, view) }
            finally {
                screen.onActivity {
                    actions.dismissDialogs()
                    view.dispose()
                    model.viewModelScope.cancel()
                }
            }
        }
    }

    private fun rows(activity: SettingsActivity) = activity.window.decorView.allViews.filterIsInstance<RecyclerView>()
        .lastOrNull { it.id == R.id.workspace_list && it.isShown }

    private fun assertRestoredAnchor(screen: FixtureActivity<SettingsActivity>, model: CloudModel,
                                     actions: CloudActions, folder: String, file: String, offset: Int) {
        try {
            wait(screen, "$folder scroll and pixel offset restored") {
                val anchor = actions.captureWorkspaceAnchor()
                model.folder.id == folder && anchor?.fileId == file && anchor.offset == offset
            }
        } catch (failure: AssertionError) {
            val observed = screen.onActivity {
                "folder=${model.folder.id}; files=${model.entries.size}; " +
                    "stored=${model.workspaceAnchor(model.location)}; visible=${actions.captureWorkspaceAnchor()}"
            }
            throw AssertionError("Expected $folder/$file @ $offset px. $observed", failure)
        }
    }
    private fun windowViews(activity: SettingsActivity) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.display == activity.window.decorView.display }
        .flatMap { it.allViews }.filter { it.isShown }

    private fun hasText(activity: SettingsActivity, text: String) =
        windowViews(activity).filterIsInstance<TextView>().any { text in it.text.lineSequence() }

    private fun see(screen: FixtureActivity<SettingsActivity>, title: String) =
        wait(screen, title) { hasText(it, title) }

    private fun click(screen: FixtureActivity<SettingsActivity>, title: String) {
        fun sheet(activity: SettingsActivity) = windowViews(activity).filterIsInstance<ListView>()
            .lastOrNull { it.id == R.id.cloud_sheet_actions }
        fun row(list: ListView) = (0 until list.childCount).firstOrNull { index ->
            list.getChildAt(index).allViews.filterIsInstance<TextView>().any { it.text.lineSequence().firstOrNull() == title }
        }
        wait(screen, title) { sheet(it)?.let(::row) != null }
        screen.onActivity {
            val list = checkNotNull(sheet(it))
            val index = checkNotNull(row(list))
            val position = list.firstVisiblePosition + index
            assertTrue(list.performItemClick(list.getChildAt(index), position, list.getItemIdAtPosition(position)))
        }
    }

    private fun wait(screen: FixtureActivity<SettingsActivity>, step: String, condition: (SettingsActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        do {
            if (screen.onActivity(condition)) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        assertTrue(step, screen.onActivity(condition))
    }

    private class DirectoryFixture(private val native: CloudApi? = null) : Gateway {
        override val supportsDriveSpace get() = native != null
        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
            val params = args.toMap()
            return when (operation) {
                "init" -> true
                "account" -> JSONObject()
                "info" -> folder(params.getValue("id").toString())
                "files" -> when (val parent = params["parent"]) {
                    "A", "B" -> JSONArray((0 until 120).map { file("$parent-${it.toString().padStart(3, '0')}", parent.toString()) })
                    "ghost" -> JSONArray()
                    else -> JSONArray(listOf(folder("A"), folder("B"), folder("ghost")))
                }
                "drive_space" -> checkNotNull(native).call(operation, *args)
                else -> null
            }
        }
    }

    companion object {
        private fun folder(id: String) = JSONObject().put("id", id).put("name", "Folder $id")
            .put("kind", "drive#folder").put("parent_id", "")
        private fun file(id: String, parent: String, name: String = id, size: Int = 1) = JSONObject()
            .put("id", id).put("name", name).put("kind", "drive#file").put("parent_id", parent).put("size", size.toString())
    }
}
