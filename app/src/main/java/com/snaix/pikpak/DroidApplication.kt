package com.snaix.pikpak

import android.app.Application
import android.os.Build
import com.snaix.pikpak.account.AccountSessions
import com.snaix.pikpak.account.AppPrivacy
import com.snaix.pikpak.library.metatube.SourceCatalog
import com.snaix.pikpak.player.PlaybackDisk
import com.snaix.pikpak.settings.AppLanguages
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.update.AppUpdateChecks
import com.snaix.pikpak.workspace.CloudModel
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class DroidApplication : Application() {
    private val coreStarted = CompletableDeferred<Unit>()
    internal suspend fun awaitCore() = coreStarted.await()

    internal val accounts by lazy { AccountSessions(noBackupFilesDir) }
    internal val appPrivacy by lazy { AppPrivacy(this) }
    internal val driveDocuments by lazy { DriveDocumentAccess(this) }
    internal val playbackDisk by lazy { PlaybackDisk(this) }
    internal val appUpdateChecks by lazy { AppUpdateChecks(appearancePreferences()) }

    private val cloudModelDelegate = lazy {
        CloudModel(this).also { it.watchLibraryProgress(this) }
    }
    internal val cloudModel by cloudModelDelegate
    internal val activeCloudModel get() = if (cloudModelDelegate.isInitialized()) cloudModel else null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguages.initialize(this)
    }

    override fun onCreate() {
        super.onCreate()
        SourceCatalog.initialize(this)
        AppLanguages.initialize(this)
        val name = if (Build.VERSION.SDK_INT >= 28) getProcessName()
            else File("/proc/self/cmdline").inputStream().bufferedReader().use { it.readLine()?.substringBefore('\u0000') }
        if (name == "$packageName:core_probe") {
            coreStarted.complete(Unit)
            return
        }
        // Hashing and loading the native library can take several frames on cold storage.
        // Consumers wait for verification before making any JNI call.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                CoreRuntime.start(this@DroidApplication)
            } catch (error: Exception) {
                android.util.Log.w("PikPak", "Core startup failed " + error.javaClass.simpleName)
            } finally {
                coreStarted.complete(Unit)
            }
        }
        if (name == packageName) WorkspaceWidget.publishPreview(this)
    }
}
