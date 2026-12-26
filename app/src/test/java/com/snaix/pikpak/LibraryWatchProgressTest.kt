package com.snaix.pikpak

import com.snaix.pikpak.library.libraryWatchEvidence
import com.snaix.pikpak.player.WatchReceipt
import com.snaix.pikpak.player.WatchRecord
import com.snaix.pikpak.player.resumeRecord
import java.time.Instant
import com.snaix.pikpak.player.localWatchRecords
import org.junit.Assert.*
import org.junit.Test

class LibraryWatchProgressTest {
    private fun at(position: Long, second: Int, title: String = "video") =
        WatchRecord(null, "file", title, position, 120_000, "2026-01-01T00:00:${second.toString().padStart(2, '0')}Z")

    private fun resume(cloud: WatchRecord, device: WatchRecord): WatchRecord {
        val local = localWatchRecords(emptyMap(), mapOf(device.fileId to device))
        return libraryWatchEvidence(listOf(cloud), local, null).first.getValue("file")
    }

    @Test fun deviceCheckpointWinsBeforeCloudAcknowledgement() {
        assertEquals(14_000L, resume(at(8_000, 1), at(14_000, 2)).resumeMs)
    }

    @Test fun newerCloudRewindWinsEvenWhenItsPositionIsEarlier() {
        assertEquals(8_000L, resume(at(8_000, 3), at(14_000, 2)).resumeMs)
        assertEquals(9_000L, resume(at(48_000, 1), at(9_000, 2)).resumeMs)
    }

    @Test fun earlierUploadCannotDisplaceThePauseThatSupersededIt() {
        val local = at(46_176, 12)
        val delayed = at(43_000, 14)
        val receipt = WatchReceipt("owner", "file", 43_000, 46_176, Instant.parse("2026-01-01T00:00:21Z"))
        assertSame(local, resumeRecord("owner", local, delayed, receipt))
        assertSame(delayed, resumeRecord("other", local, delayed, receipt))
        assertSame(delayed, resumeRecord("owner", local, delayed, receipt.copy(fileId = "other")))
        assertSame(delayed, resumeRecord("owner", local, delayed, receipt.copy(reportedMs = 45_000)))
        assertSame(delayed, resumeRecord("owner", local, delayed, null))
        assertSame(local, resumeRecord("owner", local, at(90_000, 11), null))
        assertSame(local, resumeRecord("owner", local, null, null))
    }

    @Test fun aDifferentOrLaterCloudRewindStillWins() {
        val local = at(46_176, 12)
        val receipt = WatchReceipt("owner", "file", 43_000, 46_176, Instant.parse("2026-01-01T00:00:21Z"))
        for (other in listOf(at(43_000, 22), at(44_000, 14), at(119_000, 14))) {
            assertSame(other, resumeRecord("owner", local, other, receipt))
        }
    }

    @Test fun keepNewestLegacyProgressAndDeviceTitle() {
        val value = localWatchRecords(mapOf("file" to at(25_000, 5, "")), mapOf("file" to at(18_000, 4)))
        assertEquals(at(25_000, 5), value.getValue("file"))
    }

    @Test fun nearEndDoesNotReintroduceAContinueWatchingEntry() {
        val record = resume(at(70_000, 1), at(119_000, 2))
        assertTrue(record.finished)
        assertEquals(0L, record.resumeMs)
    }
}
