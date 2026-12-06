package com.snaix.pikpak

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal const val AUTO_APP_UPDATE_CHECK = "auto_app_update_check"
internal const val AUTO_APP_UPDATE_DEFAULT = true

internal data class InstalledAppVersion(val name: String, val build: Long)

@Suppress("DEPRECATION")
internal fun Context.installedAppVersion(): InstalledAppVersion {
    val app = packageManager.getPackageInfo(packageName, 0)
    return InstalledAppVersion(app.versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(app))
}

internal data class DroidRelease(val tag: String) {
    val version get() = tag.removePrefix("v")
    val page get() = "${DroidReleases.REPOSITORY_URL}/releases/tag/$tag"

    fun isNewerThan(installed: String): Boolean {
        val candidate = stableReleaseVersionParts(tag) ?: return false
        // The independently signed QA package uses the same base version with a -test suffix.
        val current = stableReleaseVersionParts(installed.removeSuffix("-test")) ?: return false
        return isNewerRelease(candidate, current)
    }
}

internal object DroidReleases {
    private const val REPOSITORY = "Bengerthelorf/pikpak-droid"
    const val REPOSITORY_URL = "https://github.com/$REPOSITORY"
    private const val LATEST = "https://api.github.com/repos/$REPOSITORY/releases/latest"

    fun latest(): DroidRelease {
        val connection = URI(LATEST).toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "PikPak-Droid")
            val status = connection.responseCode
            if (status != 200) throw IOException("GitHub HTTP $status")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { parse(JSONObject(it.readText())) }
        } finally {
            connection.disconnect()
        }
    }

    internal fun parse(metadata: JSONObject): DroidRelease {
        require(metadata.opt("draft") == false && metadata.opt("prerelease") == false)
        val tag = metadata.getString("tag_name")
        require(stableReleaseVersionParts(tag) != null)
        val assets = metadata.getJSONArray("assets")
        require((0 until assets.length()).any { index ->
            val asset = assets.optJSONObject(index) ?: return@any false
            asset.optString("name").endsWith(".apk", ignoreCase = true) &&
                asset.optString("state") == "uploaded" && asset.optLong("size") > 0
        })
        return DroidRelease(tag)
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
