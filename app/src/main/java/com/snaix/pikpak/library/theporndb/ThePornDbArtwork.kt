package com.snaix.pikpak.library.theporndb

import com.snaix.pikpak.library.metadata.ThePornDbPoster
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal object ThePornDbArtwork {
    private const val MAX_BYTES = 3 * 1024 * 1024

    internal fun download(poster: ThePornDbPoster): ByteArray? {
        val source = thePornDbPosterUrl(poster.url) ?: return null
        val http = (URL(source).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 6_000
            readTimeout = 10_000
            setRequestProperty("Accept", "image/*")
        }
        try {
            if (http.responseCode != HttpURLConnection.HTTP_OK || http.contentLengthLong > MAX_BYTES ||
                http.contentType?.startsWith("image/", ignoreCase = true) != true) return null
            val output = ByteArrayOutputStream()
            http.inputStream.use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (output.size() > MAX_BYTES - size) return null
                    output.write(buffer, 0, size)
                }
            }
            return output.toByteArray()
        } finally {
            http.disconnect()
        }
    }
}
