package com.snaix.pikpak.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.snaix.pikpak.library.ui.LibraryClipBudget
import com.snaix.pikpak.settings.DeveloperOptions
import com.snaix.pikpak.settings.appearancePreferences
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

internal enum class StreamFailure { Expired, Range, Timeout, Offline, Tls, Http, Decode, Format, Other }

@OptIn(UnstableApi::class)
internal fun classifyStreamFailure(error: Throwable): StreamFailure {
    val causes = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(12).toList()
    val http = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    val player = error as? PlaybackException
    return when {
        http?.responseCode in setOf(401, 403, 410) -> StreamFailure.Expired
        causes.any { it is PlaybackRangeUnavailable } || http?.responseCode == 416 -> StreamFailure.Range
        causes.any { it is SocketTimeoutException } || player?.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            StreamFailure.Timeout
        causes.any { it is SSLException } -> StreamFailure.Tls
        causes.any { it is UnknownHostException || it is SocketException || it is EOFException } ||
            player?.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> StreamFailure.Offline
        http != null -> StreamFailure.Http
        player?.errorCode in 3000..3999 -> StreamFailure.Format
        player?.errorCode in 4000..4999 -> StreamFailure.Decode
        else -> StreamFailure.Other
    }
}

@OptIn(UnstableApi::class)
internal object PlaybackRetryPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val retry = longArrayOf(500L, 1_200L, 2_500L).getOrNull(loadErrorInfo.errorCount - 1) ?: return C.TIME_UNSET
        return when (classifyStreamFailure(loadErrorInfo.exception)) {
            StreamFailure.Expired, StreamFailure.Range, StreamFailure.Tls -> C.TIME_UNSET
            StreamFailure.Timeout, StreamFailure.Offline -> retry
            StreamFailure.Http -> {
                val status = (loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                if (status != null && status in 500..599) retry else C.TIME_UNSET
            }
            else -> super.getRetryDelayMsFor(loadErrorInfo)
        }
    }
}

internal class PlaybackRangeUnavailable : IOException("Playback server does not support the requested range")

internal class PlaybackReadScope {
    private val lock = Any()
    private val connections = mutableSetOf<HttpURLConnection>()
    private var stopped = false

    fun attach(connection: HttpURLConnection) {
        synchronized(lock) {
            if (stopped) throw InterruptedIOException("Playback source changed")
            connections += connection
        }
    }

    fun detach(connection: HttpURLConnection) {
        synchronized(lock) { connections -= connection }
    }

    fun cancel() {
        val obsolete = synchronized(lock) {
            stopped = true
            connections.toList().also { connections.clear() }
        }
        if (obsolete.isNotEmpty()) thread(isDaemon = true, name = "Cancel playback requests") {
            obsolete.forEach { runCatching(it::disconnect) }
        }
    }
}

/** Progressive media uses this upstream so an ignored range cannot download an unbounded prefix. */
@OptIn(UnstableApi::class)
internal class PlaybackHttpSource(
    private val reads: PlaybackReadScope? = null,
    private val clipBudget: LibraryClipBudget? = null,
    private val current: () -> Boolean,
) : BaseDataSource(true) {
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var requested: Uri? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        checkCurrent()
        transferInitializing(dataSpec)
        requested = dataSpec.uri
        val from = dataSpec.position
        val wanted = dataSpec.length
        val range = if (from != 0L || wanted != C.LENGTH_UNSET.toLong()) {
            val end = if (wanted == C.LENGTH_UNSET.toLong()) "" else (from + wanted - 1).toString()
            "bytes=$from-$end"
        } else null
        try {
            val response = connect(URL(dataSpec.uri.toString()), range, dataSpec.httpRequestHeaders)
            val status = response.responseCode
            val headers = response.headerFields.filterKeys { it != null }
            val contentRange = response.getHeaderField("Content-Range")
            if (status == 416 && contentRange?.removePrefix("bytes */")?.toLongOrNull() == from) {
                remaining = 0
            } else {
                if (status !in 200..299) {
                    throw HttpDataSource.InvalidResponseCodeException(status, null, null, headers, dataSpec, ByteArray(0))
                }
                val returned = CONTENT_RANGE.matchEntire(contentRange.orEmpty())
                if (status == 206 && (returned == null || returned.groupValues[1].toLongOrNull() != from)) {
                    throw PlaybackRangeUnavailable()
                }
                if (status != 206 && from > MAX_IGNORED_PREFIX) throw PlaybackRangeUnavailable()
                val reportedLength = response.getHeaderField("Content-Length")?.toLongOrNull()
                    ?: returned?.let {
                        val end = it.groupValues[2].toLongOrNull() ?: return@let null
                        (end - from + 1).takeIf { length -> length > 0 }
                    }
                val available = reportedLength?.minus(if (status == 206) 0L else from)
                if (available != null && available < 0L) throw EOFException()
                remaining = when {
                    wanted >= 0L && available != null -> minOf(wanted, available)
                    wanted >= 0L -> wanted
                    else -> available ?: C.LENGTH_UNSET.toLong()
                }
                input = response.inputStream
            }
            checkCurrent()
            opened = true
            transferStarted(dataSpec)
            if (status != 206 && remaining != 0L && from > 0L) discardPrefix(from)
            return remaining
        } catch (error: IOException) {
            close()
            throw error
        }
    }

    private fun connect(origin: URL, range: String?, headers: Map<String, String>): HttpURLConnection {
        var url = origin
        repeat(6) {
            checkCurrent()
            if (url.protocol != "https") throw SSLException("Playback requires HTTPS")
            if (clipBudget != null && url.userInfo != null) throw SSLException("Invalid preview address")
            clipBudget?.request()
            val response = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 5_000
                readTimeout = 5_000
                headers.forEach { (key, value) ->
                    val sameOrigin = url.host.equals(origin.host, ignoreCase = true) &&
                        (url.port.takeIf { it >= 0 } ?: url.defaultPort) == (origin.port.takeIf { it >= 0 } ?: origin.defaultPort)
                    if (sameOrigin || !key.equals("Authorization", true) && !key.equals("Cookie", true)) {
                        setRequestProperty(key, value)
                    }
                }
                setRequestProperty("Accept-Encoding", "identity")
                if (range != null) setRequestProperty("Range", range)
            }
            connection = response
            reads?.attach(response)
            val status = response.responseCode
            if (status !in setOf(301, 302, 303, 307, 308)) return response
            val address = response.getHeaderField("Location") ?: throw IOException("Playback redirect has no location")
            reads?.detach(response)
            response.disconnect()
            connection = null
            url = URL(url, address)
        }
        throw IOException("Too many playback redirects")
    }

    private fun discardPrefix(size: Long) {
        val buffer = ByteArray(16_384)
        var discarded = 0L
        while (discarded < size) {
            checkCurrent()
            val remainingPrefix = minOf(buffer.size.toLong(), size - discarded).toInt()
            val count = input?.read(buffer, 0, clipBudget?.limit(remainingPrefix) ?: remainingPrefix) ?: -1
            if (count < 0) throw EOFException()
            clipBudget?.read(count)
            discarded += count
            bytesTransferred(count)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        checkCurrent()
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val max = if (remaining < 0L) length else minOf(length.toLong(), remaining).toInt()
        val count = try {
            input?.read(buffer, offset, clipBudget?.limit(max) ?: max) ?: C.RESULT_END_OF_INPUT
        } catch (error: ProtocolException) {
            if (remaining > 0) throw EOFException("Incomplete playback response").apply { initCause(error) }
            throw error
        }
        if (count < 0 && remaining > 0) throw EOFException("Incomplete playback response")
        if (count > 0) {
            clipBudget?.read(count)
            if (remaining >= 0) remaining -= count
            bytesTransferred(count)
        }
        return count
    }

    override fun getUri(): Uri? = requested
    override fun getResponseHeaders(): Map<String, List<String>> =
        connection?.headerFields?.filterKeys { it != null }.orEmpty()

    override fun close() {
        try {
            runCatching { input?.close() }
        } finally {
            input = null
            connection?.let { active ->
                reads?.detach(active)
                active.disconnect()
            }
            connection = null
            requested = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun checkCurrent() {
        if (!current() || Thread.currentThread().isInterrupted) throw InterruptedIOException("Playback read cancelled")
    }

    companion object {
        internal const val MAX_IGNORED_PREFIX = 1L shl 20
        private val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/(?:[0-9]+|\\*)")
    }
}

internal enum class PlaybackMilestone { Open, Source, Seek, Reconnect, NetworkSwitch, Buffer, Failure }
internal data class PlaybackNetworkSample(
    val event: PlaybackMilestone,
    val milliseconds: Long,
    val route: String,
    val transport: String,
    val cached: Boolean,
    val failure: StreamFailure? = null,
    val readFailures: Int = 0,
)

internal class PlaybackNetworkMetrics(
    private val context: Context,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Frame(val event: PlaybackMilestone, val started: Long, val revision: Int)
    private var frame: Frame? = null
    private var bufferStart: Long? = null
    private var revision = 0
    private var hasFrame = false
    private var readFailures = 0
    private var route = "local"
    private var transport = "unknown"
    @Volatile private var cacheRead = false
    private val samples = ArrayDeque<PlaybackNetworkSample>()
    fun snapshot(): List<PlaybackNetworkSample> = samples.toList()

    fun source(revision: Int, uri: Uri, event: PlaybackMilestone, openedAt: Long? = null) {
        this.revision = revision
        route = if (uri.scheme != "https") "local" else runCatching {
            val proxy = ProxySelector.getDefault()?.select(URI(uri.toString()))?.firstOrNull()
            if (proxy == null || proxy.type() == Proxy.Type.DIRECT) "direct" else "proxy"
        }.getOrDefault("unknown")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = if (uri.scheme == "https") connectivity?.activeNetwork?.let(connectivity::getNetworkCapabilities) else null
        transport = when {
            network?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "vpn"
            network?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            network?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            network?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "unknown"
        }
        cacheRead = false
        readFailures = 0
        bufferStart = null
        hasFrame = false
        val clock = now()
        frame = Frame(event, openedAt?.takeIf { it in (clock - 120_000)..clock } ?: clock, revision)
    }

    fun noteCacheRead() { cacheRead = true }

    fun noteReadFailure(revision: Int) {
        if (revision == this.revision) readFailures++
    }

    fun seek(revision: Int) {
        if (revision != this.revision) return
        bufferStart = null
        readFailures = 0
        frame = Frame(PlaybackMilestone.Seek, now(), revision)
    }

    fun rendered(revision: Int, elapsed: Long) {
        val pending = frame?.takeIf { revision == it.revision && it.started <= elapsed } ?: return
        frame = null
        hasFrame = true
        emit(pending.event, elapsed - pending.started)
    }

    fun buffering(revision: Int, state: Int, playing: Boolean) {
        if (revision != this.revision) return
        if (state == Player.STATE_BUFFERING && playing && hasFrame && frame == null) {
            if (bufferStart == null) bufferStart = now()
        } else {
            val start = bufferStart
            bufferStart = null
            if (start != null && state == Player.STATE_READY && playing) emit(PlaybackMilestone.Buffer, now() - start)
        }
    }

    fun failed(revision: Int, failure: StreamFailure) {
        if (revision != this.revision) return
        emit(PlaybackMilestone.Failure, now() - (frame?.started ?: bufferStart ?: now()), failure)
        bufferStart = null
    }

    private fun emit(event: PlaybackMilestone, duration: Long, failure: StreamFailure? = null) {
        val result = PlaybackNetworkSample(event, duration.coerceAtLeast(0L), route, transport, cacheRead, failure, readFailures)
        readFailures = 0
        if (samples.size >= 32) samples.removeFirst()
        samples.addLast(result)
        if (context.appearancePreferences().getBoolean(DeveloperOptions.ENABLED, false)) {
            Log.i("PikPakPlayback", result.toString())
        }
    }
}

internal class PlaybackDownloadPriority(private val hold: (Boolean) -> Boolean) {
    private var lowSince: Long? = null
    private var readySince: Long? = null
    private var holding = false

    fun update(now: Long, active: Boolean, buffering: Boolean, ready: Boolean) {
        if (!active) {
            clear()
        } else if (buffering) {
            readySince = null
            val low = lowSince ?: now.also { lowSince = it }
            if (!holding && now - low >= 400) holding = hold(true)
        } else {
            lowSince = null
            val recovered = if (ready) readySince ?: now else null
            readySince = recovered
            if (holding && recovered != null && now - recovered >= 2_000) clear()
        }
    }

    fun clear() {
        lowSince = null
        readySince = null
        if (holding) hold(false)
        holding = false
    }
}

/** Attach upstream of the media cache. Local cache hits, sidecar subtitles and other requests
 * never contribute to the rate shown in the player. */
@OptIn(UnstableApi::class)
internal class MediaTransferListener(
    private val meter: StreamRate,
    private val caption: Uri?,
) : androidx.media3.datasource.TransferListener {
    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (isNetwork && dataSpec.uri != caption) meter.received(SystemClock.elapsedRealtime(), bytesTransferred)
    }
}
