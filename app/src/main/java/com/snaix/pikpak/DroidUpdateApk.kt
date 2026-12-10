package com.snaix.pikpak

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.snaix.pikpak.update.*
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val UPDATE_FOLDER = "droid-updates"
private const val UPDATE_MIME = "application/vnd.android.package-archive"

class DroidUpdateProvider : FileProvider()

internal object DroidUpdateApk {
    private val downloads = Mutex()

    suspend fun download(context: Context, release: DroidRelease, progress: (Int) -> Unit): File =
        downloads.withLock {
            withContext(Dispatchers.IO) {
                require(droidReleaseVersionParts(release.tag) != null && release.apkSize in 1..MAX_UPDATE_APK_BYTES)
                val work = currentCoroutineContext()
                val directory = File(context.cacheDir, UPDATE_FOLDER)
                check(directory.isDirectory || directory.mkdirs())
                val installed = context.installedAppVersion().name.removeSuffix("-test")
                val installedApk = "PikPak-Droid-$installed-arm64.apk"
                directory.listFiles()?.filter { it.name.endsWith(".part.apk") || it.name == installedApk }?.forEach(File::delete)
                val output = File(directory, release.apkName)
                if (output.isFile && isReusable(context, output, release)) return@withContext output

                var lastPercent = 0
                GitHubReleaseHttp.get(URI(release.apkUrl), asset = true) { input ->
                    storeVerified(release, output, input, progress = { bytes ->
                        work.ensureActive()
                        val percent = (bytes * 100 / release.apkSize).toInt()
                        if (percent != lastPercent) {
                            lastPercent = percent
                            progress(percent)
                        }
                    }) { candidate ->
                        work.ensureActive()
                        validateUpdatePackage(context, candidate, release)
                    }
                }
                output
            }
        }

    private fun isReusable(context: Context, file: File, release: DroidRelease): Boolean {
        if (file.length() != release.apkSize) return false
        return try {
            val expected = release.apkSha256
            if (expected != null) {
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                if (sha256Hex(digest.digest()) != expected) return false
            }
            validateUpdatePackage(context, file, release)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    internal fun storeVerified(
        release: DroidRelease,
        output: File,
        input: InputStream,
        progress: (Long) -> Unit = {},
        verifyPackage: (File) -> Unit,
    ) {
        require(release.apkSize in 1..MAX_UPDATE_APK_BYTES)
        val part = File.createTempFile("update-", ".part.apk", output.parentFile)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val count = part.outputStream().use { sink -> GitHubReleaseHttp.copy(input, sink, release.apkSize, digest, progress) }
            require(count == release.apkSize && (release.apkSha256 == null || sha256Hex(digest.digest()) == release.apkSha256))
            verifyPackage(part)
            Files.move(part.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            part.delete()
        }
    }

    @Suppress("DEPRECATION")
    fun installIntent(context: Context, file: File): Intent {
        check(file.isFile)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.$UPDATE_FOLDER", file)
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, UPDATE_MIME)
        val installer = context.packageManager.queryIntentActivities(
            intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
        ).firstOrNull()?.activityInfo ?: throw ActivityNotFoundException()
        return intent.setClassName(installer.packageName, installer.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("PikPak-Droid", uri) }
    }
}

@Suppress("DEPRECATION")
internal fun validateUpdatePackage(context: Context, file: File, release: DroidRelease) {
    val manager = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = manager.getPackageInfo(context.packageName, flags)
    val candidate = requireNotNull(manager.getPackageArchiveInfo(file.path, flags))
    require(candidate.packageName == installed.packageName)
    val expectedVersion = if (installed.versionName.orEmpty().endsWith("-test")) "${release.version}-test" else release.version
    require(candidate.versionName == expectedVersion)
    require(PackageInfoCompat.getLongVersionCode(candidate) > PackageInfoCompat.getLongVersionCode(installed))
    val trustedSigners = installed.updateSigners()
    require(trustedSigners.isNotEmpty() && candidate.updateSigners() == trustedSigners)
}

@Suppress("DEPRECATION")
private fun PackageInfo.updateSigners() =
    (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures).orEmpty().toSet()
