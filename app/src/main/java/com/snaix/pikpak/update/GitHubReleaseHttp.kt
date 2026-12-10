package com.snaix.pikpak.update

import com.snaix.pikpak.R
import com.snaix.pikpak.settings.appString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal object GitHubReleaseHttp {
    fun readBytes(input: InputStream, limit: Long): ByteArray =
        ByteArrayOutputStream().apply { copy(input, this, limit) }.toByteArray()

    fun copy(
        input: InputStream,
        output: OutputStream,
        limit: Long,
        digest: MessageDigest? = null,
        progress: (Long) -> Unit = {},
    ): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return total
            total += count
            require(total <= limit) { appString(R.string.model_core_too_much_data) }
            output.write(buffer, 0, count)
            digest?.update(buffer, 0, count)
            progress(total)
        }
    }

    internal fun assetRedirect(from: URI, location: String): URI {
        val target = from.resolve(location)
        // GitHub issues signed CDN URLs for release assets. Keep their query intact.
        require(target.scheme == "https" && target.host == "release-assets.githubusercontent.com" &&
            target.rawUserInfo == null && target.port == -1 && target.rawFragment == null
        ) { appString(R.string.model_core_untrusted_redirect) }
        return target
    }

    fun <T> get(start: URI, asset: Boolean, timeoutMs: Int = 30_000, read: (InputStream) -> T): T {
        var url = start
        repeat(5) {
            val http = url.toURL().openConnection() as HttpsURLConnection
            try {
                http.instanceFollowRedirects = false
                http.connectTimeout = 10_000
                http.readTimeout = timeoutMs
                http.setRequestProperty("User-Agent", "PikPak-Droid")
                http.setRequestProperty("Accept-Encoding", "identity")
                http.setRequestProperty("Accept", if (asset) "application/octet-stream" else "application/vnd.github+json")
                when (val status = http.responseCode) {
                    200 -> return http.inputStream.use(read)
                    301, 302, 303, 307, 308 -> {
                        require(asset) { appString(R.string.model_core_api_moved) }
                        val location = requireNotNull(http.getHeaderField("Location")) { appString(R.string.model_core_missing_location) }
                        url = assetRedirect(url, location)
                    }
                    403, 429 -> throw IOException(appString(R.string.model_github_rate_limit))
                    else -> throw IOException(appString(R.string.model_github_http_error, status))
                }
            } finally {
                http.disconnect()
            }
        }
        throw IOException(appString(R.string.model_core_redirect_limit))
    }
}

internal fun sha256Hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
