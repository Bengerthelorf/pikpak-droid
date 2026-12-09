package com.snaix.pikpak

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@SdkSuppress(minSdkVersion = 29)
class ShareBackupTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val target = instrument.targetContext
    private val app = target.applicationContext as DroidApplication
    private val authority = instrument.context.packageName + ".share-backup-fixture"
    private val first = Uri.parse("content://$authority/document/first")
    private val second = Uri.parse("content://$authority/document/second")
    private val tree = Uri.parse("content://$authority/tree/root")
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION

    @Test fun textAndMagnetRoutingSurviveAndPermissionFlagsDoNotGrantAccess() {
        val link = "https://mypikpak.com/s/fixture-link"
        val text = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
        assertNull(IncomingFiles.parse(text))
        assertEquals(link, IncomingLinks.fromIntent(text))
        val clipLink = Intent(Intent.ACTION_SEND).setType("text/uri-list").apply {
            clipData = ClipData.newRawUri("clip", Uri.parse(link))
        }
        assertNull(IncomingFiles.parse(clipLink))
        assertEquals(link, IncomingLinks.fromIntent(clipLink))
        val streamLink = Intent(Intent.ACTION_SEND).setType("text/uri-list").putExtra(Intent.EXTRA_STREAM, Uri.parse(link))
        assertNull(IncomingFiles.parse(streamLink))
        assertEquals(link, IncomingLinks.fromIntent(streamLink))
        for (intent in listOf(incoming(first).setType("image/jpeg"), incoming(first, second).setType("application/octet-stream"))) {
            assertEquals(MainActivity::class.java.name,
                intent.setPackage(target.packageName).resolveActivity(target.packageManager)?.className)
        }
        assertTrue(runCatching { IncomingFiles.parse(incoming(first).setFlags(0)) }.isFailure)
        assertTrue(runCatching { IncomingFiles.parse(incoming(Uri.parse("file:///data/private"))) }.isFailure)

        try {
            fixture("revoke", first)
            val intent = incoming(first)
            val parsed = checkNotNull(IncomingFiles.parse(intent))
            assertTrue(runCatching { IncomingFiles.read(target, parsed) }.isFailure)
            fixture("grant", first)
            assertEquals("fixture-first.txt", IncomingFiles.read(target, parsed).single().name)
            assertFalse(target.contentResolver.persistedUriPermissions.any { it.uri == first })
            fixture("revoke", first)
            assertTrue(runCatching { IncomingFiles.read(target, parsed) }.isFailure)
        } finally { fixture("revoke", first) }
    }

    @Test fun mainActivityPreviewsMultipleFilesAndOnlyQueuesAfterConsent() {
        val writes = CopyOnWriteArrayList<Pair<String, String>>()
        val gateway = fakeCloud { file -> writes.add(file.name to file.readText()) }
        val id = UUID.randomUUID().toString()
        try {
            fixture("replace", first, "initial")
            fixture("grant", first)
            fixture("grant", second)
            WorkspaceFixtureApplication(target).use { fixture ->
                val history = TransferHistory(fixture).apply { authenticate("share-fixture@example.invalid") { } }
                val binding = object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityPreCreated(activity: Activity, state: Bundle?) {
                        if (activity is MainActivity && activity.intent.getStringExtra("share-fixture") == id) {
                            activity.fixtureCloudModel = CloudModel(fixture, gateway, transferHistory = history)
                        }
                    }
                    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                    override fun onActivityStarted(activity: Activity) = Unit
                    override fun onActivityResumed(activity: Activity) = Unit
                    override fun onActivityPaused(activity: Activity) = Unit
                    override fun onActivityStopped(activity: Activity) = Unit
                    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                    override fun onActivityDestroyed(activity: Activity) {
                        if (activity is MainActivity) activity.fixtureCloudModel?.viewModelScope?.cancel()
                    }
                }
                instrument.runOnMainSync { app.registerActivityLifecycleCallbacks(binding) }
                try {
                    val launch = Intent(target, MainActivity::class.java).putExtra("share-fixture", id)
                    launchFixtureActivity(MainActivity::class.java, launch).use { screen ->
                        await(screen) { it.model.signedIn }
                        fun send() = screen.onActivity { activity ->
                            activity.startActivity(incoming(first, second).setClass(activity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
                        }
                        fun dialog(activity: MainActivity) = WindowInspector.getGlobalWindowViews().firstOrNull { window ->
                            window.display?.displayId == activity.display?.displayId &&
                                window.allViews.filterIsInstance<TextView>().any { it.text.contains("fixture-second.txt") } &&
                                window.findViewById<View>(android.R.id.button1) != null
                        }
                        send()
                        await(screen) { dialog(it) != null }
                        screen.onActivity {
                            assertTrue(writes.isEmpty())
                            checkNotNull(dialog(it)).findViewById<View>(android.R.id.button2).performClick()
                        }
                        await(screen) { dialog(it) == null }
                        assertTrue(writes.isEmpty())
                        send()
                        await(screen) { dialog(it) != null }
                        fixture("revoke", second)
                        screen.onActivity { checkNotNull(dialog(it)).findViewById<View>(android.R.id.button1).performClick() }
                        await(screen) { it.model.busy == null }
                        assertTrue("Revoked input prevents the entire shared batch", writes.isEmpty())
                        fixture("grant", second)
                        send()
                        await(screen) { dialog(it) != null }
                        screen.onActivity { checkNotNull(dialog(it)).findViewById<View>(android.R.id.button1).performClick() }
                        await(screen) { writes.size == 2 }
                        assertEquals(listOf("fixture-first.txt" to "initial", "fixture-second.txt" to "second"), writes.toList())
                        assertFalse(target.contentResolver.persistedUriPermissions.any { it.uri == first || it.uri == second })
                    }
                } finally {
                    instrument.runOnMainSync { app.unregisterActivityLifecycleCallbacks(binding) }
                }
            }
        } finally {
            fixture("revoke", first)
            fixture("revoke", second)
        }
    }

    @Test fun backupReopensItsLedgerSkipsChangesAtExistingNamesAndDoesNotRetryUncertainSends() = runBlocking {
        val writes = CopyOnWriteArrayList<Pair<String, String>>()
        val remoteNames = CopyOnWriteArrayList<String>()
        val gateway = fakeCloud(remoteNames) { file ->
            writes.add(file.name to file.readText())
            if (file.name == "fixture-second.txt") throw CloudError("network", "Synthetic acknowledgement loss")
            remoteNames.add(file.name)
        }
        fixture("replace", first, "initial")
        fixture("grant", tree)
        try {
            WorkspaceFixtureApplication(target).use { fixture ->
                val settings = BackupSettings(fixture)
                val history = TransferHistory(fixture).apply { authenticate("backup-fixture@example.invalid") { } }
                val owner = checkNotNull(history.verifiedAccountScope())
                val policy = BackupPolicy(tree, "Fixture folder", Folder("", "Fixture destination"), true,
                    wifi = false, charging = false)
                assertFalse(settings.read(owner).enabled)
                assertTrue(settings.take(tree))
                assertTrue(settings.write(owner, policy))
                assertEquals(policy, BackupSettings(fixture).read(owner))
                assertNull(settings.blocked(policy))
                suspend fun scan(): BackupReport {
                    val model = withContext(Dispatchers.Main) { CloudModel(fixture, gateway, transferHistory = history) }
                    try {
                        withTimeout(8_000) { model.observe { model.signedIn }.first { it } }
                        return withTimeout(8_000) {
                            withContext(Dispatchers.Main) {
                                model.runScheduledBackup(policy, checkNotNull(model.transferSession())) {
                                    if (!settings.hasGrant(tree)) throw UploadSourceUnavailable()
                                }
                            }
                        }
                    } finally {
                        withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
                    }
                }
                val baseline = scan()
                assertEquals(1, baseline.sent)
                assertEquals(1, baseline.review)
                assertEquals(1, baseline.skipped)
                val reopened = scan()
                assertEquals(1, reopened.unchanged)
                assertEquals(1, reopened.review)
                assertEquals(2, writes.size)
                fixture("replace", first, "changed")
                assertEquals(1, scan().conflicts)
                assertEquals(2, writes.size)
                remoteNames.clear()
                assertEquals(1, scan().sent)
                assertEquals("fixture-first.txt" to "changed", writes.last())
                fixture("revoke", tree)
                assertEquals(BackupResult.NoAccess, settings.blocked(policy))
                assertNull(settings.report("different-owner"))
            }
        } finally { fixture("revoke", tree) }
    }

    @Test fun timeWindowIncludesMidnightAndKeepsAllDayAsTheDefault() {
        assertTrue(BackupPolicy().inWindow(0))
        val overnight = BackupPolicy(start = 22 * 60, end = 6 * 60)
        assertTrue(overnight.inWindow(22 * 60))
        assertTrue(overnight.inWindow(0))
        assertFalse(overnight.inWindow(6 * 60))
        assertFalse(overnight.inWindow(14 * 60))
    }

    private fun fakeCloud(names: List<String> = emptyList(), upload: (File) -> Unit) = object : Gateway {
        override fun call(operation: String, vararg args: Pair<String, Any?>): Any? = when (operation) {
            "init" -> true
            "files" -> JSONArray(names.map { name -> JSONObject().put("id", "existing-$name").put("name", name).put("kind", "File") })
            "tasks" -> JSONArray()
            "user_info", "about" -> JSONObject()
            else -> error("Unexpected operation $operation")
        }

        override fun transfer(operation: String, control: TransferControl, progress: TransferProgress, vararg args: Pair<String, Any?>) {
            check(operation == "upload" && args.toMap()["parent"] == "")
            upload(File(args.toMap().getValue("path") as String))
        }
    }

    private fun fixture(method: String, uri: Uri, text: String? = null) {
        target.contentResolver.call(Uri.parse("content://$authority.control"), method, uri.toString(),
            text?.let { Bundle().apply { putString("text", it) } })
    }

    private fun incoming(vararg uris: Uri): Intent = Intent(
        if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE,
    ).setType("text/plain").addFlags(read).apply {
        if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0])
        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList()))
        clipData = ClipData.newRawUri("fixture", uris[0]).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
    }

    private fun await(screen: FixtureActivity<MainActivity>, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        do {
            if (screen.onActivity(condition)) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Share fixture did not settle")
    }
}
