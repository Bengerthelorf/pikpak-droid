package com.snaix.pikpak

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MetaTubeSearchTest {
    @Test fun parsesMixedAndNumericPrefixesWithoutGuessingBetweenWorks() {
        assertEquals("T28-557", metaTubeNumberInFilename("【ｔ２８－５５７】片名.mkv"))
        assertEquals("T28-557", metaTubeNumber("t28 557"))
        assertEquals("T28-557", metaTubeNumber("T28557"))
        assertEquals("中文 日本語", metaTubeQuery("中文　日本語"))
        assertEquals("052716-003", metaTubeNumber("052716_003"))
        assertEquals("050511-068", metaTubeNumberInFilename("caribpr-050511 068.mp4"))
        assertEquals("FC2-PPV-12345", metaTubeNumber("fc2ppv12345"))
        assertEquals("SSIS-448", metaTubeNumberInFilename("SSIS448_1080p_H264.mkv"))
        assertEquals("IPZZ-440", metaTubeNumberInFilename("【IPZZ-440】FIRST IMPRESSION 177.mkv"))
        assertNull(metaTubeNumberInFilename("【ABC-123】DEF-456.mp4"))
        assertNull(metaTubeNumberInFilename("ABC-123 DEF-456.mp4"))
        assertNull(metaTubeNumberInFilename("F1 2025 S01E02 H264 BT2020.mkv"))
        assertFalse(sameMetaTubeNumber("ABC-001", "ABC-0001"))
    }

    @Test fun manualSearchAcceptsTitlesAndUnfamiliarNumbersButKeepsPathValidation() {
        assertEquals("中文 日本語 Part.2", metaTubeTitle("【T28-557】中文 日本語 Part.2 [C][U].mkv"))
        assertEquals("日本語", metaTubeQuery(" 日本語 "))
        assertNull(metaTubeQuery("   "))
        assertNull(metaTubeQuery("https://example.org"))
        val data = JSONObject().put("provider", "Example").put("id", "123").put("number", "special/1").put("title", "片名")
        assertEquals("special/1", MetaTubeCandidate.from(data)?.number)
        assertNull(MetaTubeCandidate.from(data.put("id", "../123")))
    }

    @Test fun liveSearchAndArtwork() {
        val args = InstrumentationRegistry.getArguments()
        val title = args.getString("liveMetaTubeTitle")
        assumeTrue(!title.isNullOrBlank())
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        require(app.packageName.endsWith(".qa"))
        runBlocking(Dispatchers.IO) {
            val client = MetaTubeClient(checkNotNull(MetaTubeConfigStore(app).readActive()))
            val hit = client.search("T28-557", "T28-557").first()
            assertEquals(hit, client.search("t28 557").first())
            val match = client.details(hit)
            assertEquals("T28-557", match.number)
            val bytes = client.coverBytes(hit)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            assertTrue(bounds.outWidth > 0 && bounds.outHeight > 0)
            val byTitle = client.search(requireNotNull(title))
            assertTrue(byTitle.any { it.id == hit.id && it.provider == hit.provider })
            assertTrue(client.search("052716-003", "052716-003").isNotEmpty())
            android.util.Log.i("MetaTubeVerification", "provider=${hit.provider} cover=${bounds.outWidth}x${bounds.outHeight} titleHits=${byTitle.size}")
        }
    }
}
