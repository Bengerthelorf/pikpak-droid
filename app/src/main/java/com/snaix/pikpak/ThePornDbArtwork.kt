package com.snaix.pikpak

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal data class ThePornDbPoster(
    override val owner: String,
    val id: String,
    val url: String,
    override val configuration: Int,
) : AdultPoster

internal object ThePornDbArtwork {
    private const val MAX_BYTES = 3 * 1024 * 1024

    fun clear() = AdultArtwork.clear()

    suspend fun load(context: Context, poster: ThePornDbPoster): Bitmap? = AdultArtwork.load(context, poster)

    internal suspend fun download(poster: ThePornDbPoster): Bitmap? = runInterruptible(Dispatchers.IO) {
        val source = thePornDbPosterUrl(poster.url) ?: return@runInterruptible null
        val http = (URL(source).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 6_000
            readTimeout = 10_000
            setRequestProperty("Accept", "image/*")
        }
        try {
            if (http.responseCode != HttpURLConnection.HTTP_OK || http.contentLengthLong > MAX_BYTES ||
                http.contentType?.startsWith("image/", ignoreCase = true) != true) return@runInterruptible null
            val output = ByteArrayOutputStream()
            http.inputStream.use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (output.size() > MAX_BYTES - size) return@runInterruptible null
                    output.write(buffer, 0, size)
                }
            }
            decodeAdultPoster(output.toByteArray())
        } finally {
            http.disconnect()
        }
    }
}
