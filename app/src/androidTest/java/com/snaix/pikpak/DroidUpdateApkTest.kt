package com.snaix.pikpak

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class DroidUpdateApkTest {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext

    @Test fun incompleteOrTamperedDownloadCannotReplaceAnExistingApk() {
        val workspace = Files.createTempDirectory(context.cacheDir.toPath(), "update-check-").toFile()
        try {
            val apk = File(workspace, "verified.apk").apply { writeText("existing") }
            val release = DroidRelease("v0.1.4", 3, hash("new".toByteArray()))
            for (bad in listOf("ne", "bad", "new-more")) {
                var reachedPackageCheck = false
                val result = runCatching {
                    DroidUpdateApk.storeVerified(release, apk, bad.byteInputStream()) { reachedPackageCheck = true }
                }
                assertTrue(result.isFailure)
                assertFalse(reachedPackageCheck)
                assertEquals("existing", apk.readText())
                assertEquals(listOf(apk.name), workspace.list().orEmpty().toList())
            }
            assertTrue(runCatching {
                DroidUpdateApk.storeVerified(release, apk, "new".byteInputStream()) { error("Rejected package") }
            }.isFailure)
            assertEquals("existing", apk.readText())
            val downloaded = mutableListOf<Long>()
            DroidUpdateApk.storeVerified(release, apk, "new".byteInputStream(), progress = { downloaded.add(it) }) {
                assertEquals("new", it.readText())
            }
            assertEquals(listOf(3L), downloaded)
            assertEquals("new", apk.readText())
            assertEquals(listOf(apk.name), workspace.list().orEmpty().toList())
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test fun verifiedSignedUpdateReachesTheAndroidInstallerOrSourcePermission() {
        val fixtureName = InstrumentationRegistry.getArguments().getString("updateCandidate")
        assumeTrue(fixtureName == "update-candidate.apk")
        val candidate = File(context.cacheDir, requireNotNull(fixtureName))
        assertTrue(candidate.isFile)
        val release = DroidRelease("v9.77.0", candidate.length(), hash(candidate.readBytes()))
        validateUpdatePackage(context, candidate, release)
        assertTrue(runCatching { validateUpdatePackage(context, candidate, release.copy(tag = "v9.77.1")) }.isFailure)
        val running = File(context.applicationInfo.sourceDir)
        assertTrue(runCatching {
            validateUpdatePackage(context, running, release.copy(tag = "v${context.installedAppVersion().name.removeSuffix("-test")}"))
        }.isFailure)

        val directory = File(context.cacheDir, "droid-updates").apply { mkdirs() }
        val ready = File(directory, release.apkName)
        assertFalse(ready.exists())
        val permitted = context.packageManager.canRequestPackageInstalls()
        @Suppress("DEPRECATION")
        val action = if (permitted) Intent.ACTION_INSTALL_PACKAGE else Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
        val filter = IntentFilter(action).apply {
            if (permitted) {
                addDataScheme("content")
                addDataType("application/vnd.android.package-archive")
            } else addDataScheme("package")
        }
        val systemStep = instrument.addMonitor(filter, Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)

        try {
            candidate.copyTo(ready)
            launchFixtureActivity(AboutActivity::class.java, Intent(context, AboutActivity::class.java)).use { about ->
                val dialog = about.onActivity { activity ->
                    DroidUpdateDialog.forRelease(release).apply { showNow(activity.supportFragmentManager, DroidUpdateDialog.TAG) }
                }
                about.onActivity { activity ->
                    val native = dialog.requireDialog() as AlertDialog
                    assertEquals(activity.getString(R.string.app_update_download), native.getButton(AlertDialog.BUTTON_POSITIVE).text)
                    native.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                val deadline = SystemClock.elapsedRealtime() + 6_000L
                while (systemStep.hits == 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(40)
                assertEquals("Expected one $action handoff", 1, systemStep.hits)
                assertTrue(ready.isFile)
                val installer = DroidUpdateApk.installIntent(context, ready)
                @Suppress("DEPRECATION")
                val handler = context.packageManager.getActivityInfo(requireNotNull(installer.component), 0)
                assertTrue(handler.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                assertTrue(installer.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                val uri = requireNotNull(installer.data)
                assertEquals("content", uri.scheme)
                assertEquals("${context.packageName}.droid-updates", uri.authority)
                context.contentResolver.openFileDescriptor(uri, "r").use { descriptor ->
                    assertNotNull(descriptor)
                    assertEquals(release.apkSize, descriptor?.statSize)
                }
            }
        } finally {
            instrument.removeMonitor(systemStep)
            ready.delete()
        }
    }

    private fun hash(bytes: ByteArray) = sha256Hex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
