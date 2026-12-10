package com.snaix.pikpak.about

import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.DriveDirectoryQueue
import com.snaix.pikpak.drive.DriveListingCache
import com.snaix.pikpak.drive.DriveSearchCache
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters.previousOrSame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val DRIVE_ACTIVITY_WEEKS = 16
internal const val DAYS_IN_WEEK = 7

internal data class DriveActivity(val start: LocalDate, val counts: List<Int>, val incomplete: Boolean) {
    val total = counts.sum()
    val activeDays = counts.count { it > 0 }

    fun date(index: Int): LocalDate = start.plusDays(index.toLong())
}

/** Read the account's existing directory snapshots without initiating a sync. */
internal class DriveActivityReader(
    private val api: Gateway,
    private val listings: DriveListingCache,
    private val search: DriveSearchCache,
) {
    suspend fun read(owner: String, today: LocalDate, firstDay: DayOfWeek, zone: ZoneId): DriveActivity? =
        withContext(Dispatchers.IO) {
            val start = today.with(previousOrSame(firstDay)).minusWeeks(DRIVE_ACTIVITY_WEEKS - 1L)
            val days = ChronoUnit.DAYS.between(start, today).toInt() + 1
            val checkpoint = { ensureActive() }
            val indexed = try {
                if (api.supportsCachedDriveListing) api.cachedDriveListing("")?.let { root ->
                    readTree(root, api::cachedDriveListing, ActivityTally(start, zone, days), checkpoint)
                } else null
            } catch (_: CloudError) {
                null
            }
            if (indexed != null && !indexed.incomplete) return@withContext indexed

            val full = ActivityTally(start, zone, days)
            if (search.visitRows(owner, checkpoint) { row ->
                    if (!row.optString("kind").endsWith("folder", ignoreCase = true)) {
                        full.add(row.getString("id"), row.optString("created_time").cloudInstant())
                    }
                } != null
            ) return@withContext full.activity(incomplete = false)

            if (indexed != null) return@withContext indexed
            fun cached(parent: String) = listings.searchDirectory(owner, parent, "", checkpoint)?.matches
            cached("")?.let { root -> readTree(root, ::cached, ActivityTally(start, zone, days), checkpoint) }
        }

    private fun readTree(
        root: List<CloudFile>,
        children: (String) -> List<CloudFile>?,
        tally: ActivityTally,
        checkpoint: () -> Unit,
    ): DriveActivity {
        val directories = DriveDirectoryQueue()
        var incomplete = false
        while (true) {
            val parent = directories.takeNext() ?: break
            checkpoint()
            val entries = if (parent.isEmpty()) root else children(parent)
            if (entries == null) {
                incomplete = true
                continue
            }
            for (entry in entries) {
                checkpoint()
                if (entry.folder) {
                    if (entry.id.isNotBlank()) directories.enqueue(entry.id)
                } else tally.add(entry.id, entry.createdAt)
            }
        }
        return tally.activity(incomplete)
    }

    private class ActivityTally(private val start: LocalDate, private val zone: ZoneId, days: Int) {
        private val counts = IntArray(days)
        private val files = hashSetOf<String>()

        fun add(id: String, time: Instant?) {
            if (id.isBlank() || time == null) return
            val day = time.atZone(zone).toLocalDate()
            val offset = ChronoUnit.DAYS.between(start, day)
            if (offset >= 0 && offset < counts.size && files.add(id)) counts[offset.toInt()]++
        }

        fun activity(incomplete: Boolean) = DriveActivity(start, counts.toList(), incomplete)
    }
}
