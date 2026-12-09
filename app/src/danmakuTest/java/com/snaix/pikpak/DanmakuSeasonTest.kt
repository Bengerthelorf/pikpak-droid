package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuSeasonTest {
    @Test fun seasonCandidatesKeepServiceNumbersAndRejectAmbiguousOrMismatchedSlots() {
        val response = JSONObject("""
            {"animes":[{"animeId":501,"animeTitle":"Harbor Season One","episodes":[
              {"episodeId":11,"episodeTitle":"第1話"},
              {"episodeId":21,"episodeTitle":"Episode 2"},
              {"episodeId":22,"episodeTitle":"02 Another match"},
              {"episodeId":31,"episodeTitle":"S02E03"},
              {"episodeId":41,"episodeTitle":"SP 1"},
              {"episodeId":51,"episodeTitle":"OVA 2"},
              {"episodeId":61,"episodeTitle":"Finale"}
            ]},{"animeId":502,"animeTitle":"Other work","episodes":[{"episodeId":91,"episodeTitle":"1"}]}]}
        """.trimIndent())
        val results = danmakuSeasons(readDanmakuMatches(response), season = 1)
        assertEquals(2, results.size)
        val first = results.first()
        assertEquals(mapOf("Episode:1" to 11L, "Special:1" to 41L, "Ova:2" to 51L), first.episodes)
        assertEquals(mapOf("Episode:1" to 91L), results.last().episodes)
        assertTrue(danmakuSeasons(readDanmakuMatches(JSONObject()), season = 1).isEmpty())
    }

    @Test fun optInBindingAndSecondTimingAreScopedToAccountSeasonAndProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        WorkspaceFixtureApplication(context).use { fixture ->
            fun work(name: String) = checkNotNull(playbackWork(CloudFile("a", name, false, parentId = "p"), null))
            val s1 = work("Harbor S01E01.mkv")
            val s1e2 = work("Harbor S01E02.mkv")
            val s2 = work("Harbor S02E01.mkv")
            val approved = DanmakuSeason("Harbor 1", mapOf("Episode:1" to 11L, "Episode:2" to 22L))
            val a = DanmakuSeasonMemory(fixture, "owner-a")
            assertNull(a.get("service-a", s1))
            a.set("service-a", s1, approved)
            assertEquals(approved, DanmakuSeasonMemory(fixture, "owner-a").get("service-a", s1e2))
            assertNull(a.get("service-a", s2))
            assertNull(a.get("service-b", s1))
            assertNull(DanmakuSeasonMemory(fixture, "owner-b").get("service-a", s1))
            a.setOffset("service-a", "file", -1_250)
            assertEquals(-1_250, a.offset("service-a", "file"))
            assertEquals(0, a.offset("service-b", "file"))
            assertEquals(0, a.offset("service-a", "other"))
            a.set("service-a", s1, null)
            assertNull(a.get("service-a", s1))
        }
    }
}
