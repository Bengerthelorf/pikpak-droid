package com.snaix.pikpak

import android.Manifest
import android.content.Intent
import android.content.pm.ShortcutManager
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.allViews
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.viewModelScope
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SystemIntegrationTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext

    @Test fun documentIdsBelongToTheirPublishedAccountAndPrivacyEpoch() {
        val app = context.applicationContext as DroidApplication
        val provider = checkNotNull(context.packageManager.resolveContentProvider(app.driveDocuments.authority, 0))
        assertTrue(provider.exported && provider.grantUriPermissions)
        assertEquals(Manifest.permission.MANAGE_DOCUMENTS, provider.readPermission)
        assertEquals(Manifest.permission.MANAGE_DOCUMENTS, provider.writePermission)

        val account = AccountSession(AccountProfile("fixture-account-a", null, "fixture-scope-a"), "generation-a")
        val lease = DriveDocumentAccess.Lease(account, 0, 0)
        val file = DriveDocumentAccess.Entry('f', "fixture-item_123")
        val origin = app.driveDocuments
        val id = origin.encode(lease, file)
        assertEquals(file, origin.decode(lease, id))
        assertNull(origin.decode(lease.copy(privacyEpoch = 1), id))
        assertNull(origin.decode(lease.copy(settingRevision = 1), id))
        assertNull(origin.decode(lease.copy(account = account.copy(generation = "generation-b")), id))
        assertNull(origin.decode(lease, id.substringBefore('.') + ".forged"))
        assertNull(origin.decode(lease, origin.encode(lease, DriveDocumentAccess.Entry('f', "../escape"))))
        assertNull(origin.decode(lease, origin.encode(lease, DriveDocumentAccess.Entry('r', "not-root"))))
        if (!origin.enabled) {
            val roots = DocumentsContract.buildRootsUri(origin.authority)
            context.contentResolver.query(roots, null, null, null, null)?.use { assertEquals(0, it.count) }
                ?: error("Missing provider cursor")
        }
    }

    @Test fun proxyReadsOffsetsAndRejectsUnservedBytesAfterAuthorizationEnds() {
        val file = File.createTempFile("document-fixture-", ".bin", context.cacheDir)
        val worker = HandlerThread("document-fixture").apply { start() }
        val allowed = AtomicBoolean(true)
        val released = CountDownLatch(1)
        val size = 1 shl 20
        val expected = ByteArray(size) { ((it xor (it ushr 12)) and 0xff).toByte() }
        try {
            file.writeBytes(expected)
            val stream = RandomAccessFile(file, "r")
            val descriptor = DriveDocumentDescriptor(stream, Handler(worker.looper), allowed::get, released::countDown)
            val storage = context.getSystemService(StorageManager::class.java)
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, descriptor, Handler(worker.looper)).use { proxy ->
                descriptor.watchGrant()
                val result = ByteArray(32)
                assertEquals(32, Os.pread(proxy.fileDescriptor, result, 0, 32, 65_519))
                assertTrue(result.contentEquals(expected.copyOfRange(65_519, 65_551)))
                assertEquals(32, Os.pread(proxy.fileDescriptor, result, 0, 32, 5))
                assertTrue(result.contentEquals(expected.copyOfRange(5, 37)))
                allowed.set(false)
                assertTrue(runCatching {
                    Os.pread(proxy.fileDescriptor, result, 0, 32, 960_012)
                }.exceptionOrNull() is ErrnoException)
                assertTrue(released.await(4, TimeUnit.SECONDS))
                assertFalse(runCatching { Os.write(proxy.fileDescriptor, result, 0, 3) }.isSuccess)
            }
        } finally {
            worker.quitSafely()
            file.delete()
        }
    }

    @Test fun launcherPublishesGenericActionsAndRejectsUnregisteredFolder() {
        val launch = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        instrument.runOnMainSync { LauncherShortcuts.publish(context) }
        val shortcuts = context.getSystemService(ShortcutManager::class.java).dynamicShortcuts
        val wanted = setOf(LauncherShortcuts.DRIVE, LauncherShortcuts.RESUME, LauncherShortcuts.DOWNLOAD)
        assertEquals(wanted, shortcuts.map { it.id }.intersect(wanted))
        for (shortcut in shortcuts.filter { it.id in wanted }) {
            val intent = checkNotNull(shortcut.intent)
            assertEquals(shortcut.id, LauncherShortcuts.read(intent))
            assertEquals(setOf("shortcut"), intent.extras?.keySet())
            assertEquals(MainActivity::class.java.name, intent.component?.className)
        }
        val account = AccountSession(AccountProfile("fixture", null, "fixture"), "generation")
        assertNull(LauncherShortcuts.verifiedFolder(context, "folder-forged", account))
        assertNull(LauncherShortcuts.read(Intent(launch).putExtra("shortcut", LauncherShortcuts.DOWNLOAD)))
    }

    @Test fun wideWorkspaceKeyboardNavigationKeepsFolderOnShrink() = runBlocking {
        WorkspaceFixtureApplication(context).use { fixture ->
            val model = withContext(Dispatchers.Main) {
                fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
                val history = TransferHistory(fixture)
                history.authenticate("system-pane@example.invalid") { }
                CloudModel(fixture, PaneGateway(), transferHistory = history)
            }
            try {
                withTimeout(10_000) { model.observe { model.signedIn && model.hasDriveListing }.first { it } }
                launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                    val workspace = screen.onActivity { host ->
                        WorkspaceView(host, model, CloudActions(host, model)).also { host.setContentView(it.root) }
                    }
                    try {
                        fun resize(widthDp: Int) = screen.onActivity { host ->
                            host.findViewById<View>(R.id.workspace_panes).apply {
                                layoutParams = layoutParams.apply { width = host.dp(widthDp) }
                            }
                        }
                        resize(900)
                        await(screen, "wide folder pane") { host ->
                            val pane = host.findViewById<WideDrivePane>(R.id.workspace_folder_pane)
                            pane.visibility == View.VISIBLE &&
                                pane.allViews.filterIsInstance<TextView>().any { it.text == "Alpha Folder" }
                        }
                        screen.onActivity { host ->
                            val row = host.findViewById<WideDrivePane>(R.id.workspace_folder_pane).allViews
                                .filterIsInstance<TextView>().first { it.text == "Alpha Folder" }
                            assertTrue(row.requestFocus())
                            assertEquals(row, host.currentFocus)
                            row.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                            row.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                        }
                        await(screen, "nested listing after keyboard selection") { host ->
                            model.folder.id == "A" && host.findViewById<ViewGroup>(R.id.workspace_list).allViews
                                .filterIsInstance<TextView>().any { it.text == "only-A.txt" }
                        }
                        resize(500)
                        await(screen, "narrow folder listing") { host ->
                            host.findViewById<View>(R.id.workspace_folder_pane).visibility == View.GONE
                        }
                        assertEquals("A", model.folder.id)
                        resize(900)
                        await(screen, "wide folder after growing") { host ->
                            host.findViewById<View>(R.id.workspace_folder_pane).visibility == View.VISIBLE
                        }
                        assertEquals("A", model.folder.id)
                    } finally {
                        screen.onActivity { workspace.dispose() }
                    }
                }
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    private fun <T : AppCompatActivity> await(screen: FixtureActivity<T>, message: String, ready: (T) -> Boolean) {
        val expiry = SystemClock.elapsedRealtime() + 8_000
        do {
            if (screen.onActivity(ready)) return
            SystemClock.sleep(40)
        } while (SystemClock.elapsedRealtime() < expiry)
        error(message)
    }

    private class PaneGateway : Gateway {
        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
            "init" -> true
            "files" -> when (args.toMap()["parent"]) {
                "A" -> JSONArray(listOf(JSONObject().put("id", "a1").put("name", "only-A.txt")
                    .put("kind", "drive#file").put("size", "4").put("parent_id", "A")))
                else -> JSONArray(listOf(JSONObject().put("id", "A").put("name", "Alpha Folder")
                    .put("kind", "drive#folder").put("parent_id", "")))
            }
            "account" -> JSONObject()
            else -> null
        }
    }
}
