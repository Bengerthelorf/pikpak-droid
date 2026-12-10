package com.snaix.pikpak.player

import android.util.Xml
import java.io.BufferedInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import org.xmlpull.v1.XmlPullParser

private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
private const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
private const val MAX_BODY = 128 * 1024
private const val TIMEOUT = 2_500

internal data class DlnaCandidate(val address: Inet4Address, val description: URI)

/** Isolated receiver controls. A selected, receiver-reachable local source is required to load media. */
internal class DlnaTransport private constructor(private val control: URI, private val address: Inet4Address) {
    fun load(media: URI, localSource: Inet4Address) {
        require(localSource.isSiteLocalAddress || localSource.isLoopbackAddress && address.isLoopbackAddress)
        require(localHttp(media, localSource) && media.rawQuery == null)
        send("SetAVTransportURI", "CurrentURI" to media.toASCIIString(), "CurrentURIMetaData" to "")
    }

    fun play() { send("Play", "Speed" to "1") }
    fun pause() { send("Pause") }
    fun stop() { send("Stop") }

    fun seek(positionMs: Long) {
        require(positionMs in 0..MAX_POSITION_MS)
        val seconds = positionMs / 1_000
        val target = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        send("Seek", "Unit" to "REL_TIME", "Target" to target)
    }

    fun positionMs(): Long? {
        val value = readXml(send("GetPositionInfo")) { parser ->
            if (parser.name == "RelTime") parser.nextText() else null
        } ?: return null
        val parts = POSITION.matchEntire(value.trim())?.groupValues ?: return null
        return ((parts[1].toLong() * 60 + parts[2].toLong()) * 60 + parts[3].toLong()) * 1_000 +
            parts[4].padEnd(3, '0').toLong()
    }

    private fun send(action: String, vararg arguments: Pair<String, String>): ByteArray {
        val body = buildString {
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>")
            append("<u:$action xmlns:u=\"$AV_TRANSPORT\"><InstanceID>0</InstanceID>")
            arguments.forEach { (key, value) -> append("<$key>${escapeXml(value)}</$key>") }
            append("</u:$action></s:Body></s:Envelope>")
        }.toByteArray()
        return request(control, address, action, body)
    }

    companion object {
        private val POSITION = Regex("([0-9]{1,4}):([0-5][0-9]):([0-5][0-9])(?:\\.([0-9]{1,3}))?")
        private const val MAX_POSITION_MS = 35_999_999_999L

        fun discover(
            local: Inet4Address,
            destination: InetSocketAddress = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(239.toByte(), 255.toByte(), 255.toByte(), 250.toByte())), 1900),
        ): List<DlnaCandidate> {
            require(local.isSiteLocalAddress || local.isLoopbackAddress && destination.address.isLoopbackAddress)
            val multicast = destination.address.hostAddress + ":" + destination.port
            val request = ("M-SEARCH * HTTP/1.1\r\nHOST: $multicast\r\nMAN: \"ssdp:discover\"\r\n" +
                "MX: 1\r\nST: $RENDERER\r\n\r\n").toByteArray(Charsets.US_ASCII)
            return DatagramSocket(InetSocketAddress(local, 0)).use { socket ->
                socket.send(DatagramPacket(request, request.size, destination))
                val limit = deadline()
                val found = linkedSetOf<DlnaCandidate>()
                while (found.size < 24) {
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    socket.soTimeout = remaining(limit) ?: break
                    try { socket.receive(packet) } catch (_: SocketTimeoutException) { break }
                    val sender = packet.address as? Inet4Address ?: continue
                    if (!sender.isSiteLocalAddress && !(local.isLoopbackAddress && sender == local)) continue
                    val lines = packet.data.decodeToString(packet.offset, packet.offset + packet.length).split("\r\n")
                    if (lines.firstOrNull()?.startsWith("HTTP/1.1 200 ") != true) continue
                    if (header(lines, "st") != RENDERER) continue
                    val locationHeader = header(lines, "location") ?: continue
                    val location = runCatching { URI(locationHeader) }.getOrNull() ?: continue
                    if (localHttp(location, sender)) found.add(DlnaCandidate(sender, location))
                }
                found.toList()
            }
        }

        fun connect(candidate: DlnaCandidate): DlnaTransport {
            val (address, description) = candidate
            require(address.isSiteLocalAddress || address.isLoopbackAddress)
            val document = request(description, address)
            var service: String? = null
            var control: String? = null
            val path = readXml(document) { parser ->
                when (parser.name) {
                    "service" -> {
                        service = null
                        control = null
                        while (parser.next() != XmlPullParser.END_DOCUMENT) {
                            when {
                                parser.eventType == XmlPullParser.END_TAG && parser.name == "service" -> break
                                parser.eventType == XmlPullParser.START_TAG && parser.name == "serviceType" -> service = parser.nextText()
                                parser.eventType == XmlPullParser.START_TAG && parser.name == "controlURL" -> control = parser.nextText()
                            }
                        }
                        control.takeIf { service == AV_TRANSPORT }
                    }
                    else -> null
                }
            } ?: throw IOException("AVTransport unavailable")
            val endpoint = description.resolve(path)
            require(localHttp(endpoint, address))
            return DlnaTransport(endpoint, address)
        }
    }
}

private fun localHttp(uri: URI, address: Inet4Address): Boolean =
    uri.scheme == "http" && uri.host == address.hostAddress && uri.userInfo == null && uri.fragment == null &&
        (uri.port == -1 || uri.port in 1..65535) && uri.toASCIIString().length <= 2048

private fun header(lines: List<String>, key: String): String? = lines.drop(1).mapNotNull {
    if (it.substringBefore(':').equals(key, ignoreCase = true)) it.substringAfter(':', "").trim() else null
}.singleOrNull()

private fun deadline() = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT.toLong())
private fun remaining(deadline: Long): Int? = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt()
    .takeIf { it > 0 }

private fun request(uri: URI, address: Inet4Address, action: String? = null, body: ByteArray = ByteArray(0)): ByteArray {
    require(localHttp(uri, address))
    return Socket().use { socket ->
        val limit = deadline()
        val port = uri.port.takeIf { it != -1 } ?: 80
        socket.connect(InetSocketAddress(address, port), TIMEOUT)
        val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        val headers = buildString {
            append(if (action == null) "GET" else "POST")
            append(" $path HTTP/1.1\r\nHost: ${address.hostAddress}:$port\r\nConnection: close\r\n")
            if (action != null) {
                append("Content-Type: text/xml; charset=\"utf-8\"\r\n")
                append("SOAPAction: \"$AV_TRANSPORT#$action\"\r\nContent-Length: ${body.size}\r\n")
            }
            append("\r\n")
        }
        socket.getOutputStream().apply { write(headers.toByteArray()); write(body); flush() }
        val input = BufferedInputStream(socket.getInputStream())
        socket.soTimeout = remaining(limit) ?: throw SocketTimeoutException()
        fun next(): Int {
            if (remaining(limit) == null) throw SocketTimeoutException()
            return input.read()
        }
        fun line(): String = buildString {
            while (length < 4096) {
                val byte = next()
                if (byte < 0) throw IOException("Incomplete HTTP response")
                if (byte == 10) return@buildString
                if (byte != 13) append(byte.toChar())
            }
            throw IOException("Oversize HTTP header")
        }
        val response = line()
        if (!Regex("HTTP/1\\.[01] 200(?: .*)?").matches(response)) throw IOException("Receiver rejected request")
        val lines = mutableListOf(response)
        while (true) {
            val line = line()
            if (line.isEmpty()) break
            if (lines.size >= 40) throw IOException("Too many HTTP headers")
            lines.add(line)
        }
        val result = java.io.ByteArrayOutputStream()
        fun copy(count: Int) {
            if (count < 0 || count > MAX_BODY - result.size()) throw IOException("Oversize HTTP response")
            repeat(count) {
                val byte = next()
                if (byte < 0) throw IOException("Incomplete HTTP body")
                result.write(byte)
            }
        }
        when (header(lines, "transfer-encoding")?.lowercase(Locale.ROOT)) {
            "chunked" -> {
                while (true) {
                    val count = line().substringBefore(';').toIntOrNull(16) ?: throw IOException("Invalid HTTP chunk")
                    if (count == 0) break
                    copy(count)
                    if (line().isNotEmpty()) throw IOException("Invalid HTTP chunk delimiter")
                }
            }
            null -> {
                val length = header(lines, "content-length")
                if (length != null) copy(length.toIntOrNull() ?: throw IOException("Invalid content length"))
                else while (true) {
                    val byte = next()
                    if (byte < 0) break
                    if (result.size() >= MAX_BODY) throw IOException("Oversize HTTP response")
                    result.write(byte)
                }
            }
            else -> throw IOException("Unsupported HTTP encoding")
        }
        result.toByteArray()
    }
}

private fun <T> readXml(bytes: ByteArray, visit: (XmlPullParser) -> T?): T? {
    val xml = bytes.toString(Charsets.UTF_8)
    if ("<!DOCTYPE" in xml || "<!ENTITY" in xml) throw IOException("XML declarations forbidden")
    val parser = Xml.newPullParser().apply { setInput(xml.reader()) }
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        if (parser.eventType == XmlPullParser.START_TAG) visit(parser)?.let { return it }
    }
    return null
}

private fun escapeXml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
