package com.snaix.pikpak

import android.net.Uri
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class DuplicateNativeTest {
    @Test fun installedCoreOnlyReadsSameSizeCandidatesAndPagesTheAccountIndex() {
        val settings = InstrumentationRegistry.getArguments()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val api = CloudApi(context)
        val expected = settings.getString("expectedDriveDuplicates")?.toBooleanStrict() ?: false
        assertEquals(expected, api.supportsDriveDuplicates)
        if (!expected) return
        val directory = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "duplicate-native-").toFile()
        val endpoints = listOf("PIKPAK_DRIVE_BASE_URL", "PIKPAK_AUTH_BASE_URL")
        val original = endpoints.associateWith(Os::getenv)
        val timestamp = "2026-12-07T01:00:00Z"
        val hash = "A".repeat(40)
        val token = "duplicate-native-fixture"
        fun init(owner: String) = api.sessionCall("init", File(directory, "$owner.json").apply {
            writeText(JSONObject().put("access_token", "fixture-token").put("refresh_token", "fixture-refresh")
                .put("expires_at_unix", 4102444800L).put("user_id", owner).toString())
        }, null, null)
        fun file(id: String, parent: String, bytes: String, name: String = id) = JSONObject().put("id", id)
            .put("kind", "drive#file").put("name", name).put("parent_id", parent).put("size", bytes).put("modified_time", timestamp)
        try {
            lateinit var snapshot: String
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 10_000
                for (key in endpoints) Os.setenv(key, "http://127.0.0.1:" + server.localPort, true)
                assertEquals(true, init("duplicates-a"))
                val a = file("a", "", "42", "shared-name")
                val b = file("b", "B", "42")
                val c = file("c", "B", "42", "shared-name")
                val folder = JSONObject().put("id", "B").put("kind", "drive#folder").put("name", "B").put("parent_id", "")
                val list = JSONObject().put("files", JSONArray(listOf(folder, a, b, c, file("unique", "", "88")))).put("sync_time", timestamp)
                val replies = listOf("/drive/v1/files" to list, "/drive/v1/files/a" to JSONObject(a.toString()).put("hash", hash.lowercase()),
                    "/drive/v1/files/b" to JSONObject(b.toString()).put("hash", hash),
                    "/drive/v1/files/c" to JSONObject(c.toString()).put("hash", "B".repeat(40)))
                val fixture = FutureTask {
                    for ((path, reply) in replies) {
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val reader = socket.getInputStream().bufferedReader()
                            val request = reader.readLine().split(" ")
                            assertEquals("GET", request.first())
                            val uri = Uri.parse("http://localhost" + request[1])
                            assertEquals(path, uri.path)
                            if (path == "/drive/v1/files") assertEquals("*", uri.getQueryParameter("parent_id"))
                            while (!reader.readLine().isNullOrEmpty()) Unit
                            val bytes = reply.toString().encodeToByteArray()
                            socket.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                    "Content-Length: " + bytes.size + "\r\nConnection: close\r\n\r\n").encodeToByteArray())
                                write(bytes)
                            }
                        }
                    }
                }
                Thread(fixture, "duplicate-fixture-http").apply { isDaemon = true; start() }
                api.call("folder_stats_begin", "scan" to token)
                api.call("folder_index_sync", "scan" to token)
                val first = DuplicateProgress.from(api.call("drive_duplicate_scan", "scan" to token, "limit" to 1) as JSONObject)
                assertEquals(2, first.remaining)
                api.call("folder_stats_cancel", "scan" to token)
                api.call("folder_stats_begin", "scan" to token)
                val last = DuplicateProgress.from(api.call("drive_duplicate_scan", "scan" to token, "limit" to 2) as JSONObject)
                assertEquals(0, last.remaining)
                snapshot = last.snapshot
                assertEquals(first.snapshot, snapshot)
                fixture.get(11, TimeUnit.SECONDS)
            }
            fun read(vararg args: Pair<String, Any?>) = DuplicatePage.from(api.call("drive_duplicate_page",
                "snapshot" to snapshot, "limit" to 1, *args) as JSONObject)
            val group = read().groups.single()
            assertEquals(DuplicateKey(hash, 42u), group.key)
            assertEquals(2, group.count)
            val first = read("group" to group.key.json())
            val second = read("group" to group.key.json(), "offset" to checkNotNull(first.next))
            assertEquals(setOf("/shared-name", "/B/b"), (first.files + second.files).map(DuplicateMember::path).toSet())
            assertEquals("name_only", read("review" to true, "offset" to 1).files.single().reason)
            assertEquals(true, init("duplicates-b"))
            val access = runCatching { read() }
            assertFalse(access.isSuccess)
            assertEquals("index_unavailable", (access.exceptionOrNull() as CloudError).code)
        } finally {
            runCatching { api.call("folder_stats_cancel", "scan" to token) }
            original.forEach { (key, value) -> if (value == null) Os.unsetenv(key) else Os.setenv(key, value, true) }
            try { api.call("init") } finally { directory.deleteRecursively() }
        }
    }
}
