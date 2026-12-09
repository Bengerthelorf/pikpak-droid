package com.snaix.pikpak

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class ThePornDbClientTest {
    @Test fun matchesOnlyTheExactExternalIdAndKeepsTheLibraryNumber() = runBlocking {
        val record = item("target", "Sample001").put("description", "Synopsis").put("date", "2024-06-10")
            .put("duration", 5400).put("site", JSONObject().put("name", "Sample studio"))
            .put("performers", JSONArray().put(JSONObject().put("name", "Sample performer")))
            .put("tags", JSONArray().put(JSONObject().put("name", "Sample tag")))
            .put("poster_image", "https://outside.invalid/poster.jpg")
            .put("posters", JSONObject().put("medium", "https://cdn.theporndb.net/test.jpg"))
        lateinit var connection: Response
        val client = ThePornDbClient("test-read-token") { url ->
            assertEquals("https://api.theporndb.net/jav?external_id=SAMPLE-001&per_page=25", url.toString())
            Response(url, page(item("other", "SAMPLE-01"), item("wrong", "SAMPLE-0012"), record, record)).also {
                connection = it
            }
        }

        val matched = checkNotNull(client.match("sample_001"))
        assertEquals("target", matched.id)
        assertEquals("SAMPLE-001", matched.number)
        assertEquals("Synopsis", matched.summary)
        assertEquals("2024-06-10", matched.release)
        assertEquals(90, matched.duration)
        assertEquals("Sample studio", matched.studio)
        assertEquals(listOf("Sample performer"), matched.cast)
        assertEquals(listOf("Sample tag"), matched.genres)
        assertEquals("https://cdn.theporndb.net/test.jpg", matched.posterUrl)
        assertEquals(matched, ThePornDbMatch.from(matched.json()))
        assertEquals("GET", connection.requestMethod)
        assertEquals("Bearer test-read-token", connection.getRequestProperty("Authorization"))
        assertFalse(connection.instanceFollowRedirects)
    }

    @Test fun rejectsAmbiguousTruncatedAndNonmatchingSearches() = runBlocking {
        val target = item("target", "SAMPLE-001")
        val scenarios = listOf(
            page(target, item("duplicate", "SAMPLE_001").put("title", "")),
            page(target, item("", "SAMPLE001")),
            page(target).put("meta", JSONObject().put("last", 2)),
            page(target).put("meta", JSONObject().put("total", 2)),
            page(*Array(26) { index -> item("id-$index", "SAMPLE-001") }),
            page(item("wrong", "SAMPLE-0001"), item("alias-only", "OTHER-001").put("title", "SAMPLE-001")),
        )
        scenarios.forEach { data ->
            val client = ThePornDbClient("test-read-token") { Response(it, data) }
            assertNull(client.match("SAMPLE-001"))
        }
    }

    @Test fun triesTheExactSkuWhenNoExactExternalIdExists() = runBlocking {
        val queries = mutableListOf<String>()
        val client = ThePornDbClient("test-read-token") { url ->
            queries += url.query
            val item = item("target", "unrelated").put("sku", "fc210101")
            Response(url, if (queries.size == 1) page() else page(item))
        }
        assertEquals("FC2-PPV-10101", client.match("FC2-PPV-10101")?.number)
        assertEquals(listOf("external_id=FC2-PPV-10101&per_page=25", "sku=FC2-PPV-10101&per_page=25"), queries)
    }

    @Test fun checksCredentialWithoutSendingAMediaIdentifier() = runBlocking {
        val client = ThePornDbClient("test-read-token") { url ->
            assertEquals("https://api.theporndb.net/auth/user", url.toString())
            Response(url, JSONObject().put("data", JSONObject().put("id", 42)))
        }
        client.check()
    }

    @Test fun honorsCooldownAndPreservesOtherHttpFailures() = runBlocking {
        var now = 15L
        var calls = 0
        val client = ThePornDbClient("test-read-token", elapsed = { now }) { url ->
            calls++
            if (calls == 1) Response(url, JSONObject(), status = 429, retryAfter = "12")
            else Response(url, JSONObject(), status = 401)
        }
        suspend fun failure() = runCatching { client.check() }.exceptionOrNull() as ThePornDbFailure

        val throttled = failure()
        assertEquals(429, throttled.status)
        assertEquals(12L, throttled.retryAfterSeconds)
        now += 4000
        assertEquals(8L, failure().retryAfterSeconds)
        assertEquals(1, calls)
        now += 8000
        assertEquals(401, failure().status)
        assertEquals(2, calls)
    }

    @Test fun boundsTheJsonStreamAndAcceptsOnlyOwnedHttpsPosterHosts() = runBlocking {
        val client = ThePornDbClient("test-read-token") { url ->
            Response(url, body = ByteArray(1024 * 1024 + 1), contentLength = -1L)
        }
        assertTrue(runCatching { client.check() }.exceptionOrNull() is IOException)
        assertEquals("https://thumb.theporndb.net/local.jpg", thePornDbPosterUrl("https://thumb.theporndb.net/local.jpg"))
        assertNull(thePornDbPosterUrl("http://cdn.theporndb.net/local.jpg"))
        assertNull(thePornDbPosterUrl("https://cdn.theporndb.net.outside.invalid/local.jpg"))
        assertNull(thePornDbPosterUrl("https://cdn.theporndb.net@outside.invalid/local.jpg"))
        assertNull(thePornDbPosterUrl("https://cdn.theporndb.net:444/local.jpg"))
        assertNull(thePornDbPosterUrl("https://api.theporndb.net/local.jpg"))
    }

    private fun item(id: String, number: String) = JSONObject().put("id", id).put("external_id", number).put("title", "Sample title")

    private fun page(vararg items: JSONObject) = JSONObject().put("data", JSONArray(items.asList()))

    private class Response(
        url: URL,
        private val body: ByteArray,
        private val status: Int = 200,
        private val retryAfter: String? = null,
        private val contentLength: Long = body.size.toLong(),
    ) : HttpURLConnection(url) {
        constructor(url: URL, data: JSONObject, status: Int = 200, retryAfter: String? = null) :
            this(url, data.toString().encodeToByteArray(), status, retryAfter)

        override fun getResponseCode() = status
        override fun getContentLengthLong() = contentLength
        override fun getHeaderField(name: String?) = retryAfter.takeIf { name.equals("Retry-After", ignoreCase = true) }
        override fun getInputStream() = body.inputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }
}
