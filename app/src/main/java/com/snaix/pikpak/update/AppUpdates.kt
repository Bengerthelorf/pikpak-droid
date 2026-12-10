package com.snaix.pikpak.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.pm.PackageInfoCompat
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val AUTO_APP_UPDATE_CHECK = "auto_app_update_check"
internal const val AUTO_APP_UPDATE_DEFAULT = true
internal const val DROID_RELEASE_PACKAGE = "com.snaix.pikpak"
internal const val MAX_UPDATE_APK_BYTES = 256L * 1024 * 1024

private val droidFixNumber = Regex("[1-9][0-9]*")

internal fun droidReleaseVersionParts(version: String): List<String>? {
    val base = version.substringBefore(".fix.")
    val parts = stableReleaseVersionParts(base) ?: return null
    val fix = if (base == version) "0" else version.substringAfter(".fix.").takeIf(droidFixNumber::matches) ?: return null
    return parts + fix
}

internal data class InstalledAppVersion(val name: String, val build: Long)

@Suppress("DEPRECATION")
internal fun Context.installedAppVersion(): InstalledAppVersion {
    val app = packageManager.getPackageInfo(packageName, 0)
    return InstalledAppVersion(app.versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(app))
}

internal data class DroidRelease(val tag: String, val apkSize: Long, val apkSha256: String?) {
    val version get() = tag.removePrefix("v")
    val page get() = "${DroidReleases.REPOSITORY_URL}/releases/tag/$tag"
    val apkName get() = "PikPak-Droid-$version-arm64.apk"
    val apkUrl get() = "${DroidReleases.REPOSITORY_URL}/releases/download/$tag/$apkName"

    fun isNewerThan(installed: String): Boolean {
        val candidate = droidReleaseVersionParts(tag) ?: return false
        // The independently signed QA package uses the same base version with a -test suffix.
        val current = droidReleaseVersionParts(installed.removeSuffix("-test")) ?: return false
        return isNewerRelease(candidate, current)
    }
}

internal object DroidReleases {
    private const val REPOSITORY = "Bengerthelorf/pikpak-droid"
    const val REPOSITORY_URL = "https://github.com/$REPOSITORY"
    private const val LATEST = "https://api.github.com/repos/$REPOSITORY/releases/latest"
    private const val MAX_METADATA = 1024L * 1024
    private val sha256Digest = Regex("sha256:([a-fA-F0-9]{64})")

    fun latest(): DroidRelease = GitHubReleaseHttp.get(URI(LATEST), asset = false, timeoutMs = 8_000) { input ->
        parse(JSONObject(GitHubReleaseHttp.readBytes(input, MAX_METADATA).toString(Charsets.UTF_8)))
    }

    internal fun parse(metadata: JSONObject): DroidRelease {
        require(metadata.opt("draft") == false && metadata.opt("prerelease") == false)
        val tag = metadata.getString("tag_name")
        require(droidReleaseVersionParts(tag) != null)
        val assets = metadata.getJSONArray("assets")
        val name = "PikPak-Droid-${tag.removePrefix("v")}-arm64.apk"
        val apk = requireNotNull((0 until assets.length()).mapNotNull(assets::optJSONObject)
            .filter { it.optString("name") == name }.singleOrNull())
        require(apk.optString("state") == "uploaded")
        val size = apk.opt("size")
        require(size is Int || size is Long)
        val bytes = (size as Number).toLong()
        require(bytes in 1..MAX_UPDATE_APK_BYTES)
        val digest = if (apk.isNull("digest")) null else requireNotNull(sha256Digest.matchEntire(apk.getString("digest")))
            .groupValues[1].lowercase()
        return DroidRelease(tag, bytes, digest).also { require(apk.optString("browser_download_url") == it.apkUrl) }
    }
}

internal class AppUpdateChecks(
    private val preferences: SharedPreferences,
    private val source: () -> DroidRelease = DroidReleases::latest,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    suspend fun manual(): DroidRelease = lock.withLock { fetch() }

    suspend fun automatic(): DroidRelease? = lock.withLock {
        if (!preferences.getBoolean(AUTO_APP_UPDATE_CHECK, AUTO_APP_UPDATE_DEFAULT)) return@withLock null
        val lastCheck = preferences.getLong(LAST_CHECK, -1L)
        if (lastCheck >= 0 && clock() - lastCheck in 0 until CHECK_INTERVAL) return@withLock null
        try {
            fetch()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The About page offers an immediate retry and shows errors from manual checks.
            null
        }
    }

    private suspend fun fetch(): DroidRelease {
        preferences.edit().putLong(LAST_CHECK, clock()).apply()
        return withContext(Dispatchers.IO) { source() }
    }

    private companion object {
        const val LAST_CHECK = "app_update_last_check"
        const val CHECK_INTERVAL = 24 * 60 * 60 * 1000L
    }
}
