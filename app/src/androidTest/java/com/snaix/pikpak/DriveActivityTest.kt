package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

class DriveActivityTest {
    private val today = LocalDate.of(2026, 3, 16)
    private val zone = ZoneId.of("Asia/Shanghai")
    private val owner = "fixture-owner"

    @Test fun countsOnlyCurrentFilesWithinTheLocalCalendarWindow() = runBlocking {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { context ->
            val nextDayInShanghai = CloudFile("new", "new.txt", false, created = "2026-03-15T16:05:00Z")
            val replies = mapOf(
                "" to listOf(CloudFile("folder", "folder", true, created = "2026-03-16T00:00:00Z"), nextDayInShanghai),
                "folder" to listOf(
                    nextDayInShanghai,
                    CloudFile("older", "older.txt", false, created = "2026-03-15T15:55:00Z"),
                    CloudFile("future", "future.txt", false, created = "2026-03-16T17:00:00Z"),
                    CloudFile("outside", "outside.txt", false, created = "2025-11-16T00:00:00Z"),
                    CloudFile("modified", "modified.txt", false, modified = "2026-03-16T00:00:00Z"),
                ),
            )
            val calls = mutableListOf<String>()
            val indexed = object : Gateway {
                override val supportsCachedDriveListing = true
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
                    check(operation == "drive_list_cached")
                    val parent = args.toMap().getValue("parent") as String
                    calls += parent
                    return JSONArray(replies.getValue(parent).map(CloudFile::listingJson))
                }
            }
            val reader = DriveActivityReader(indexed, DriveListingCache(context), DriveSearchCache(context))
            val activity = checkNotNull(reader.read(owner, today, DayOfWeek.MONDAY, zone))
            assertEquals(listOf("", "folder"), calls)
            assertFalse(activity.incomplete)
            assertEquals(DayOfWeek.MONDAY, activity.start.dayOfWeek)
            assertEquals(today, activity.date(activity.counts.lastIndex))
            assertEquals(2, activity.total)
            assertEquals(2, activity.activeDays)
            assertEquals(listOf(1, 1), activity.counts.takeLast(2))
        }
    }

    @Test fun distinguishesAMissingCacheFromAKnownEmptyOrPartialDrive() = runBlocking {
        WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).use { context ->
            val api = object : Gateway {
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any? =
                    error("Unexpected API request $operation")
            }
            val directory = DriveListingCache(context)
            val search = DriveSearchCache(context)
            val reader = DriveActivityReader(api, directory, search)
            assertNull(reader.read(owner, today, DayOfWeek.MONDAY, zone))
            val folder = CloudFile("folder", "folder", true)
            assertTrue(directory.write(owner, "", listOf(folder), directory.beginRead()))
            assertTrue(checkNotNull(reader.read(owner, today, DayOfWeek.MONDAY, zone)).incomplete)
            val matching = CloudFile("child", "file", false, created = "2026-03-15T16:05:00Z")
            assertTrue(search.write(owner, JSONArray().put(matching.listingJson()), 123L, DriveSearchCache.cleared.value) {})
            assertEquals(1, checkNotNull(reader.read(owner, today, DayOfWeek.MONDAY, zone)).total)
            assertFalse(checkNotNull(reader.read(owner, today, DayOfWeek.MONDAY, zone)).incomplete)
            assertNull(reader.read("another-owner", today, DayOfWeek.MONDAY, zone))
            assertTrue(directory.write("another-owner", "", emptyList(), directory.beginRead()))
            val empty = checkNotNull(reader.read("another-owner", today, DayOfWeek.MONDAY, zone))
            assertEquals(0, empty.total)
            assertFalse(empty.incomplete)
        }
    }
}
