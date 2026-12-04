package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import android.util.Base64
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread
import org.json.JSONObject

class DanmakuTest {
    private val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val cache = DanmakuCache(directory, "test")

    @Test fun cacheSeparatesAccountsAndRefreshesExpiredOrDamagedEntries() {
        val root = java.io.File(directory, java.util.UUID.randomUUID().toString())
        var calls = 0
        fun read(owner: String) = DanmakuCache(root, owner).load("service", "/comments", "episode",
            { JSONObject().put("count", ++calls) }, { it.getInt("count") })
        try {
            assertEquals(1, read("a"))
            assertEquals(1, read("a"))
            val entry = root.resolve("danmaku").listFiles()!!.single()
            assertTrue(entry.setLastModified(1L))
            assertEquals(2, read("a"))
            entry.writeText("{}")
            assertEquals(3, read("a"))
            assertEquals(4, read("b"))
            assertEquals(3, read("a"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun liveOfficialSearchAndComments() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveDanmaku") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = DanDanPlay.official(context, cache)
        assertTrue(provider.configured)
        for ((title, number) in listOf("葬送的芙莉莲" to "1", "你的名字" to "")) {
            val matches = provider.search(title, number)
            val episode = matches.episodes.firstOrNull { it.label.contains(title) }
                ?: error("No matching title for $title")
            val comments = provider.comments(episode.id)
            assertTrue("Empty comments for $title", comments.isNotEmpty())
            android.util.Log.i("DanmakuLive", "$title episode=${episode.id} count=${comments.size}")
        }
    }

    @Test fun suggestsEditableTitlesForEpisodeAndMovieSearch() {
        assertEquals(DanmakuQuery("Example", "2"), danmakuSearchQuery("[Group] Example.S01E02.1080p.mkv"))
        assertEquals(DanmakuQuery("Example Movie"), danmakuSearchQuery("Example.Movie.2024.1080p.mp4"))
        assertEquals(DanmakuQuery("示例", "12"), danmakuSearchQuery("示例 第12集.mkv"))
    }

    @Test fun distinctServicesHaveDistinctBindingsAndAcceptEitherBaseAddressFormat() {
        val first = DanDanPlay.compatible("https://example.invalid/tenant/token", cache)
        assertTrue(first.configured)
        assertEquals(first.serviceId, DanDanPlay.compatible("https://EXAMPLE.invalid:443/tenant/token/api/v2/", cache).serviceId)
        assertNotEquals(first.serviceId, DanDanPlay.compatible("https://example.invalid/tenant/another-token", cache).serviceId)
        assertNotEquals(first.serviceId, DanDanPlay.OFFICIAL)
        for (bad in listOf("http://example.invalid", "https://username@example.invalid", "https://example.invalid/?query=1")) {
            assertTrue(runCatching { DanDanPlay.compatible(bad, cache) }.isFailure)
        }
    }

    @Test fun xmlUsesXmlColorColumnAndSkipsUnsupportedModes() {
        val xml = """<i><d p="4.5,5,25,16711680,0">B &amp; C</d><d p="1,1,20,255">A</d>
            <d p="2,7,42,255">special</d><d p="NaN,1,25,0">bad</d></i>"""
        val list = readDanmakuXml(xml.byteInputStream())
        assertEquals(listOf("A", "B & C"), list.map { it.text })
        assertEquals(listOf(1000L, 4500L), list.map { it.timeMs })
        assertEquals(0xffff0000.toInt(), list.last().color)
        assertTrue(runCatching { readDanmakuXml("<!DOCTYPE i><i/>".byteInputStream()) }.isFailure)
    }

    @Test fun searchesProgramThenLoadsSignedCommentsViaUnsignedRedirectAndCaches() {
        val tls = loopbackTls(InstrumentationRegistry.getInstrumentation().context)
        tls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val origin = URL("https://127.0.0.1:${server.localPort}")
            val serve = FutureTask {
                repeat(5) { i ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().substringAfter("GET ").substringBefore(" HTTP")
                        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
                            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        if (i < 2) {
                            assertEquals("fixture", headers["x-appid"])
                            val data = "fixture" + headers["x-timestamp"] + path.substringBefore('?') + "secret"
                            val expected = MessageDigest.getInstance("SHA-256").digest(data.toByteArray())
                            assertEquals(Base64.encodeToString(expected, Base64.NO_WRAP), headers["x-signature"])
                        } else {
                            assertNull(headers["x-signature"])
                            assertNull(headers["x-appid"])
                            assertNull(headers["x-timestamp"])
                        }
                        val body = when (i) {
                            0 -> {
                                assertTrue(path.startsWith("/api/v2/search/episodes?anime="))
                                """{"success":true,"animes":[{"animeTitle":"Example","episodes":[{"episodeId":9876543210,"episodeTitle":"Movie"}]}]}"""
                            }
                            1 -> {
                                assertEquals("/api/v2/comment/9876543210?withRelated=true", path)
                                ""
                            }
                            2 -> {
                                assertEquals("/cdn/comments", path)
                                """{"comments":[{"p":"3.5,4,255,123","m":"hello"}]}"""
                            }
                            3 -> {
                                assertEquals("/tenant/my%2Dkey/api/v2/search/episodes?anime=Example&v2=true&episode=2", path)
                                """{"animes":[{"animeTitle":"Example","episodes":[{"episodeId":7,"episodeTitle":"Two"}]}]}"""
                            }
                            else -> {
                                assertEquals("/tenant/my%2Dkey/api/v2/comment/7?withRelated=true", path)
                                """{"comments":[{"p":"2,1,255,123","m":"custom"}]}"""
                            }
                        }
                        val status = if (i == 1) "302 Found\r\nLocation: $origin/cdn/comments" else "200 OK"
                        socket.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\n" +
                            "Connection: close\r\nContent-Type: application/json\r\n\r\n$body").toByteArray())
                    }
                }
            }
            thread(isDaemon = true) { serve.run() }
            val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
            try {
                HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
                val provider = DanDanPlay(cache, "fixture", "secret", origin)
                assertFalse(DanDanPlay(cache, "", "").configured)
                val episode = provider.search("Example").episodes.single()
                assertEquals(9876543210L, episode.id)
                val comment = provider.comments(episode.id).single()
                assertEquals(DanmakuComment(3500, 4, 0xff0000ff.toInt(), "hello"), comment)
                val reopened = DanDanPlay(DanmakuCache(directory, "test"), "fixture", "secret", origin)
                assertEquals(episode, reopened.search("Example").episodes.single())
                assertEquals(listOf(comment), reopened.comments(episode.id))
                val custom = DanDanPlay.compatible("$origin/tenant/my%2Dkey/api/v2/", cache)
                val privateEpisode = custom.search("Example", "2").episodes.single()
                assertEquals(7L, privateEpisode.id)
                assertEquals("custom", custom.comments(privateEpisode.id).single().text)
                serve.get()
            } finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            }
        }
    }
}
