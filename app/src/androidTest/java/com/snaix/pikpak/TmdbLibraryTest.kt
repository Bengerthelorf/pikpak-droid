package com.snaix.pikpak

import android.app.Activity
import android.app.Application
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.View.MeasureSpec
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.allViews
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class TmdbLibraryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun detailResumeUsesVerifiedRecencyAndKeepsNewCloudReplayAfterAnOlderLocalEnd() {
        val first = CloudFile("one", "Title S01E01.mp4", false)
        val second = CloudFile("two", "Title S02E01.mp4", false)
        val source = LibrarySource(Folder("", "Fixture"), files = listOf(first, second))
        val works = LibraryAccount(sources = listOf(source)).works(emptyMap())
        val all = works.flatMap(LibraryWork::media)
        val firstTime = Instant.parse("2026-01-02T00:00:00Z")
        val new = WatchRecord(null, "two", "Title", 31_000, 80_000, firstTime.plusSeconds(60).toString())
        val old = WatchRecord(null, "one", "Title", 55_000, 80_000, firstTime.toString())
        val legacyEnd = VideoQueue(listOf(QueueVideo.from(second)), "two", ended = true, duration = 80_000,
            progressAt = firstTime.toEpochMilli())
        val (history, finished) = libraryWatchEvidence(listOf(old, new), emptyMap(), legacyEnd)
        fun presentation(records: Map<String, WatchRecord>, ended: Set<String> = emptySet()) =
            LibraryPresentation("fixture", listOf(source), works, emptyMap(), records, false,
                finishedLocally = ended, currentQueueFile = legacyEnd.current)
        assertTrue(finished.isEmpty())
        assertEquals(new, presentation(history, finished).resumeFor(all))

        val (local, ended) = libraryWatchEvidence(emptyList(), mapOf(first.id to
            WatchRecord(null, first.id, first.name, 18_000L, null, null)), null)
        val resume = presentation(local, ended).resumeFor(all)
        assertEquals(18_000L, resume?.resumeMs)
        assertEquals(null, resume?.durationMs)
        assertEquals(null, presentation(emptyMap()).resumeFor(all))
        val (stillEnded, completed) = libraryWatchEvidence(listOf(new), emptyMap(),
            legacyEnd.copy(progressAt = firstTime.plusSeconds(120).toEpochMilli()))
        assertEquals(null, presentation(stillEnded, completed).resumeFor(all))
    }

    @Test fun sourceBadgesRequireOriginalFileEvidenceAndTrackRoles() {
        val folder = JSONObject().put("medias", JSONArray().put(JSONObject().put("is_origin", false)
            .put("video", JSONObject().put("width", 3840).put("height", 2160))))
        assertEquals(null, ScreenFileDetails.from(folder))
        val owner = "fixture-source-evidence"
        val file = "source"
        val key = checkNotNull(OriginalMediaKey.of(owner, file, "hash|date|1024"))
        assertEquals(null, OriginalMediaKey.of(owner, file, "||1024"))
        fun format(mime: String) = Format.Builder().setSampleMimeType(mime)
        fun group(id: String, format: Format) = Tracks.Group(TrackGroup(id, format), false,
            intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))
        val pq = ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build()
        val video = group("v", format(MimeTypes.VIDEO_H265).setColorInfo(pq).build())
        val audio = group("a", format(MimeTypes.AUDIO_E_AC3_JOC).setChannelCount(6)
            .setRoleFlags(C.ROLE_FLAG_DESCRIBES_VIDEO).build())
        val subtitles = group("s", format(MimeTypes.APPLICATION_SUBRIP).build())
        val sdh = group("sdh", format(MimeTypes.APPLICATION_SUBRIP).setRoleFlags(C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND).build())
        val tracks = Tracks(listOf(video, audio, subtitles, sdh))
        val read = checkNotNull(OriginalTracks.read(tracks, 80_000, includeText = true))
        assertEquals(OriginalColor.Pq, read.color)
        assertTrue(read.atmos && read.audioDescription && read.subtitles && read.sdh)
        assertFalse(read.cc)
        LibraryOriginalFormats.remember(key, read, includesText = true)
        val original = ScreenFileDetails(3840, 2160, "hevc", "eac3")
        val labels = LibraryFileFormat(file, original, key).labels(context)
        assertTrue(labels.containsAll(listOf("4K", "HEVC", "HDR · PQ", "Dolby Atmos", "SDH")))
        for (different in listOf(key.copy(owner = "other"), key.copy(fileId = "other"), key.copy(version = "other|date|1024"))) {
            assertEquals(null, LibraryOriginalFormats[different])
        }
        val sidecar = checkNotNull(OriginalTracks.read(tracks, 80_000, includeText = false))
        assertFalse(sidecar.subtitles || sidecar.sdh || sidecar.cc)
        val normal = Tracks(listOf(group("v", format(MimeTypes.VIDEO_H265).build()),
            group("a", format(MimeTypes.AUDIO_E_AC3).build()), subtitles))
        val normalRead = checkNotNull(OriginalTracks.read(normal, 80_000, includeText = true))
        assertEquals(null, normalRead.color)
        assertFalse(normalRead.atmos || normalRead.cc || normalRead.sdh)
    }

    @Test @SdkSuppress(minSdkVersion = 30)
    fun detailMeasuresLightDarkAndLargeTextOnTheDevice() {
        val run = InstrumentationRegistry.getArguments().getString("tmdbRun").orEmpty()
        data class Mode(val name: String, val night: Int, val width: Int, val height: Int, val scale: Float)
        val modes = listOf(
            Mode("light", Configuration.UI_MODE_NIGHT_NO, 360, 680, 1f),
            Mode("dark", Configuration.UI_MODE_NIGHT_YES, 360, 680, 1f),
            Mode("large", Configuration.UI_MODE_NIGHT_YES, 280, 590, 2f),
            Mode("landscape", Configuration.UI_MODE_NIGHT_NO, 530, 290, 1.25f),
        )
        instrumentation.runOnMainSync {
            for (mode in modes) {
                val configuration = Configuration(context.resources.configuration).apply {
                    uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or mode.night
                    fontScale = mode.scale
                    orientation = if (mode.width > mode.height) Configuration.ORIENTATION_LANDSCAPE
                        else Configuration.ORIENTATION_PORTRAIT
                }
                val styled = ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.AppTheme)
                val scope = CoroutineScope(Dispatchers.Main.immediate)
                val holder = LibraryWorkHeroHolder(styled, scope)
                val title = "很長的繁體中文作品標題從烏雲下開始"
                val list = listOf(Choice(styled.getString(R.string.screen_season_value, 1), Symbol.Movie, selected = false) {},
                    Choice(styled.getString(R.string.screen_season_value, 2), Symbol.Movie, selected = true) {})
                val cta = styled.getString(R.string.library_continue_part, styled.getString(R.string.screen_episode_value, 1))
                var pressed = false
                val client = TmdbClient { _, _, _ -> error("The detached layout fixture must not request images") }
                val poster = TmdbPoster("fixture", "/portrait.jpg", client)
                val backdrop = TmdbPoster("fixture", "/wide.jpg", client, TmdbArt.Backdrop)
                val hero = LibraryHero(backdrop, poster, title, "2024", cta,
                    WatchRecord(null, "fixture", title, 124_000L, 240_000L, null), { pressed = true }, list)
                assertEquals(poster, hero.primaryArtwork(landscape = false))
                assertEquals(backdrop, hero.primaryArtwork(landscape = true))
                assertEquals(backdrop, hero.copy(selectedHero = backdrop).primaryArtwork(landscape = false))
                holder.bind(hero)
                val outer = android.widget.ScrollView(styled).apply {
                    setBackgroundColor(styled.themeColor(android.R.attr.colorBackground))
                    addView(holder.itemView)
                }
                val width = styled.dp(mode.width)
                val height = styled.dp(mode.height)
                val detail = LibraryDetailLayout(styled, {}, {}).apply {
                    show(outer)
                    setPageTitle(styled.getString(R.string.library_title))
                }
                val cutout = Insets.of(styled.dp(11), styled.dp(31), styled.dp(6), 0)
                val insetFixture = WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, styled.dp(24), 0, 0))
                    .setInsets(WindowInsetsCompat.Type.displayCutout(), cutout)
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, styled.dp(19)))
                    .build()
                ViewCompat.dispatchApplyWindowInsets(detail, insetFixture)
                detail.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
                detail.layout(0, 0, width, height)
                val button = outer.allViews.filterIsInstance<TextView>().first { it.text == cta }
                val heading = outer.allViews.filterIsInstance<TextView>().first { it.text == title }
                val artwork = detail.findViewById<View>(R.id.library_detail_artwork)
                val back = detail.findViewById<View>(R.id.library_detail_back)
                val more = detail.findViewById<View>(R.id.library_detail_more)
                assertEquals(0, artwork.left)
                assertEquals(0, artwork.top)
                assertEquals(width, artwork.width)
                assertTrue(artwork.height >= styled.dp(if (mode.width > mode.height) 140 else 320))
                assertTrue(back.left >= cutout.left + styled.dp(14))
                assertTrue(back.top >= cutout.top + styled.dp(6))
                assertTrue(more.right <= width - cutout.right - styled.dp(14))
                assertEquals(styled.dp(19), outer.paddingBottom)
                assertTrue(button.height >= styled.controlTouchSize)
                assertTrue(heading.height > 0 && androidx.core.view.ViewCompat.isAccessibilityHeading(heading))
                val titleBounds = Rect(0, 0, heading.width, heading.height)
                val actionBounds = Rect(0, 0, button.width, button.height)
                outer.offsetDescendantRectToMyCoords(heading, titleBounds)
                outer.offsetDescendantRectToMyCoords(button, actionBounds)
                assertTrue(actionBounds.top > titleBounds.bottom)
                assertTrue(button.performClick() && pressed)
                if (run.matches(Regex("[a-z0-9-]{1,60}"))) {
                    val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    detail.draw(Canvas(image))
                    File(context.cacheDir, "tmdb-$run-${mode.name}.png").outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    image.recycle()
                }
            }
        }
        evidence("LIBRARY_ANIMATORS_ENABLED ${android.animation.ValueAnimator.areAnimatorsEnabled()}")
        evidence("LIBRARY_FIXTURE_INSETS left=11dp top=31dp right=6dp bottom=19dp")
    }

    @Test fun detailArtworkTintFollowsThePosterAndKeepsBothThemesReadable() {
        val artwork = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff239fb1.toInt()) }
        val tint = LibraryArtworkColors.from(artwork)
        for (night in listOf(Configuration.UI_MODE_NIGHT_YES, Configuration.UI_MODE_NIGHT_NO)) {
            val configuration = Configuration(context.resources.configuration).apply {
                uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or night
            }
            val styled = ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.AppTheme)
            val colors = tint.forTheme(styled)
            val hue = FloatArray(3)
            androidx.core.graphics.ColorUtils.colorToHSL(colors.surface, hue)
            assertTrue(hue[0] in 175f..205f)
            val text = checkNotNull(styled.contentTextColors()).defaultColor
            val secondary = styled.contentTextColors(secondary = true)?.defaultColor ?: text
            for (surface in listOf(colors.surface, colors.bottom)) {
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(text, surface) >= 4.5)
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(secondary, surface) >= 4.5)
            }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 33)
    fun genreCardsUseTheSharedGlassShaderOnTheDevice() {
        val glass = LiquidGlassPane(context.resources.displayMetrics.density)
        val backdrop = android.graphics.LinearGradient(0f, 0f, 320f, 190f,
            0x4534758c, 0x19234353, android.graphics.Shader.TileMode.CLAMP)
        val shader = checkNotNull(glass.shader(320f, 190f, 30f, backdrop))
        assertTrue(shader is android.graphics.RuntimeShader)
        assertTrue(shader === glass.shader(330f, 190f, 30f, backdrop, lightAngleDegrees = 90f, highlightStrength = .35f))
        assertTrue(shader === glass.shader(330f, 190f, 30f, null, highlightsEnabled = false, edgeShadeStrength = .4f))
    }

    @Test fun genrePosterFanProjectsOnlyTheFrontPosterIntoTheReservedGutter() {
        instrumentation.runOnMainSync {
            val styled = ContextThemeWrapper(context, R.style.AppTheme)
            val scope = CoroutineScope(Dispatchers.Main.immediate)
            val client = TmdbClient { _, _, _ -> error("The detached genre card must not request artwork") }
            val posters = listOf(TmdbPoster("fixture", "/one.jpg", client), TmdbPoster("fixture", "/two.jpg", client))
            for (rail in listOf(true, false)) {
                val holder = LibraryGenreHolder(styled, scope, rail)
                val cell = holder.itemView as android.view.ViewGroup
                val card = cell.getChildAt(0) as LibraryGenreCardView
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    for (count in 1..2) {
                        cell.layoutDirection = direction
                        card.layoutDirection = direction
                        holder.bind(LibraryGenreCard("Genre", "$count works", posters.take(count))) {}
                        val width = styled.dp(if (rail) 166 else 196)
                        cell.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                        cell.layout(0, 0, width, cell.measuredHeight)
                        val fan = card.getChildAt(0) as android.view.ViewGroup
                        assertEquals(3, fan.childCount)
                        assertEquals(if (count == 1) View.INVISIBLE else View.VISIBLE, fan.getChildAt(1).visibility)
                        for (index in 0 until fan.childCount) {
                            val leaf = fan.getChildAt(index)
                            val frame = android.graphics.RectF(0f, 0f, leaf.width.toFloat(), leaf.height.toFloat())
                            leaf.matrix.mapRect(frame)
                            frame.offset((fan.left + leaf.left).toFloat(), (fan.top + leaf.top).toFloat())
                            if (index == 2) {
                                assertTrue("The front poster should extend above the card", frame.top < 0)
                                assertTrue("The front poster should extend past the card end",
                                    if (fan.layoutDirection == View.LAYOUT_DIRECTION_RTL) frame.left < 0 else frame.right > card.width)
                                frame.offset(card.left.toFloat(), card.top.toFloat())
                                assertTrue("The projected poster must fit in its cell: $frame",
                                    frame.left >= 0 && frame.top >= 0 && frame.right <= width && frame.bottom <= cell.height)
                            } else assertTrue("The two rear layers stay contained: $frame",
                                frame.left >= 0 && frame.top >= 0 && frame.right <= card.width && frame.bottom <= card.height)
                        }
                    }
                }
            }
        }
    }

    @Test fun recordSystemTrustForOfficialEndpointsWithoutCredentials() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("tmdbProbe") == "true")
        val urls = mapOf(
            "API" to "https://api.themoviedb.org/3/configuration",
            "CDN" to "https://image.tmdb.org/t/p/w185/1E5baAaEse26fej7uHcjOgEE2t2.jpg",
        )
        for ((service, url) in urls) {
            val connection = (URL(url).openConnection() as HttpsURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                useCaches = false
                instanceFollowRedirects = false
            }
            try {
                evidence("TMDB_${service}_PROBE HTTP ${connection.responseCode}")
            } catch (error: Exception) {
                evidence("TMDB_${service}_PROBE ${error.javaClass.simpleName}")
            } finally {
                connection.disconnect()
            }
        }
    }

    @Test
    fun autoMatchUsesTheOriginalNameAndRejectsAmbiguousOrPartialPages() = runBlocking {
        val file = CloudFile("film", "10 Things I Hate About You (1999).mkv", false, parentId = "")
        val source = LibrarySource(Folder("", "Fixture"), files = listOf(file))
        val work = LibraryAccount(sources = listOf(source)).works(emptyMap()).single()
        val query = checkNotNull(work.tmdbQuery())
        assertEquals(TmdbQuery(TmdbKind.Movie, "10 Things I Hate About You", 1999), query)
        assertEquals(null, work.copy(category = LibraryCategory.Unclassified).tmdbQuery())
        val wanted = JSONObject("""{"id":4951,"title":"對面的惡女看過來","original_title":"10 Things I Hate About You","release_date":"1999-03-30","poster_path":"/poster.jpg"}""")
        val wrongYear = JSONObject(wanted.toString()).put("id", 17).put("release_date", "2024-01-01")
        val sameYear = JSONObject(wanted.toString()).put("id", 18)
        val token = "synthetic-token-for-tests-only-00000000"
        suspend fun find(results: List<JSONObject>, pages: Int = 1): TmdbWork? {
            val client = TmdbClient { url, header, _ ->
                assertTrue(header == token)
                assertEquals("/3/search/movie", url.path)
                val parameters = Uri.parse(url.toString())
                assertEquals(query.title, parameters.getQueryParameter("query"))
                assertEquals("1999", parameters.getQueryParameter("primary_release_year"))
                assertEquals("zh-TW", parameters.getQueryParameter("language"))
                assertEquals("false", parameters.getQueryParameter("include_adult"))
                JSONObject().put("results", JSONArray(results)).put("total_pages", pages).toString().encodeToByteArray()
            }
            return client.match(token, query, "zh-TW")
        }
        val match = checkNotNull(find(listOf(wanted, wrongYear)))
        assertEquals(4951, match.id)
        assertEquals("/poster.jpg", match.poster)
        assertEquals(null, find(listOf(wanted, sameYear)))
        assertEquals(null, find(listOf(wanted), pages = 2))

        val fallback = TmdbClient { url, _, _ ->
            when (url.path) {
                "/3/movie/4951" -> JSONObject(wanted.toString()).apply { remove("poster_path") }.toString()
                "/3/movie/4951/images" -> {
                    val parameters = Uri.parse(url.toString())
                    assertEquals("zh,en,null", parameters.getQueryParameter("include_image_language"))
                    """{"backdrops":[{"file_path":"/backdrop.jpg"}],"posters":[]}"""
                }
                else -> error("Unexpected details path")
            }.encodeToByteArray()
        }
        val localized = checkNotNull(fallback.details(token, match.identity, "zh-TW"))
        assertEquals("/backdrop.jpg", localized.backdrop)
        assertTrue(localized.detailsLoaded && localized.artworkChecked)
        assertEquals(null, localized.poster)

        WorkspaceFixtureApplication(context).use { fixture ->
            val store = TmdbCatalog(fixture)
            val epoch = TmdbCatalog.revision.value
            val legacy = match.copy(id = 19)
            assertTrue(store.bind("owner", "zh-TW", setOf("manual"), legacy, epoch))
            assertFalse(store.bindAutomatic("owner", "zh-TW", setOf("manual"), match, epoch))
            assertTrue(store.bindAutomatic("owner", "zh-TW", setOf(file.id), match, epoch))
            assertTrue(store.refresh("owner", "zh-TW", localized, epoch))
            assertEquals("/poster.jpg", store.library("owner", "zh-TW").works[file.id]?.poster)
            assertTrue(store.library("other", "zh-TW").links.isEmpty())
            store.removeAutomatic("owner", setOf("manual", file.id))
            assertEquals(mapOf("manual" to legacy.identity), store.library("owner", "en-US").links)
        }
    }

    @Test
    fun datedShortTitleAndFilmEditionsProduceMovieQueries() {
        val movieTitle = "Neon Genesis Evangelion The End of Evangelion"
        val names = listOf(
            "F1 (2025).mkv",
            "$movieTitle (1997) [BD chs] - pt2.mp4",
            "$movieTitle (1997) [BD chs] - pt1.mp4",
            "$movieTitle (1997) [Death and Rebirth + End of Evangelion].mkv",
        )
        val files = names.mapIndexed { index, name -> CloudFile("film$index", name, false, parentId = "movie") }
        val account = LibraryAccount(sources = listOf(LibrarySource(Folder("movie", "Films"), files = files)))
        val works = account.works(emptyMap())
        assertEquals(2, works.size)
        assertEquals(TmdbQuery(TmdbKind.Movie, "F1", 2025), works.single { it.title == "F1" }.tmdbQuery())
        val film = works.single { it.title == movieTitle }
        assertEquals(TmdbQuery(TmdbKind.Movie, movieTitle, 1997), film.tmdbQuery())
        assertEquals(listOf(null, 1, 2), film.seasons.single().slots.map { it.part?.episode })
        assertEquals(names.last(), film.seasons.single().slots.first().versions.single().file.name)

        val identity = TmdbIdentity(TmdbKind.Movie, 18491)
        val cached = account.works(emptyMap(), mapOf("film1" to identity, "film2" to identity))
        assertEquals(3, cached.single { it.title == movieTitle }.media.size)
        val conflicting = account.works(emptyMap(), mapOf("film1" to identity, "film3" to TmdbIdentity(TmdbKind.Movie, 21832)))
        assertEquals(2, conflicting.single { it.title == movieTitle }.media.size)
        assertTrue(conflicting.single { it.media.singleOrNull()?.file?.name == names.last() }.title.contains("Death and Rebirth"))
        assertNull(parseScreenTitle("$movieTitle (1997) [Trailer + Interview].mkv").filmEditionTitle())
        assertNull(parseScreenTitle("$movieTitle (1997) [S01E02].mkv").filmEditionTitle())
    }

    @Test
    fun sameTitleAndYearMoviesRequireAnUnambiguousSourceDuration() = runBlocking {
        val query = TmdbQuery(TmdbKind.Movie, "Dogman", 2023)
        val token = "synthetic-token-for-tests-only-00000000"
        fun client(secondRuntime: Int = 20) = TmdbClient { url, _, _ ->
            when (url.path) {
                "/3/search/movie" -> """
                    {"results":[
                        {"id":1187474,"title":"Dogman","original_title":"Dogman","release_date":"2023-06-04"},
                        {"id":944401,"title":"人犬","original_title":"Dogman","release_date":"2023-09-27"}
                    ]}
                """.trimIndent()
                "/3/movie/1187474" -> """{"runtime":$secondRuntime}"""
                "/3/movie/944401" -> """{"runtime":115}"""
                else -> error("Unexpected TMDB path")
            }.encodeToByteArray()
        }
        assertNull(client().match(token, query, "zh-TW"))
        assertEquals(944401, client().match(token, query, "zh-TW") { 6870.0 }?.id)
        assertEquals(1187474, client().match(token, query, "zh-TW") { 1200.0 }?.id)
        assertNull(client(112).match(token, query, "zh-TW") { 6870.0 })
        assertNull(client(0).match(token, query, "zh-TW") { 6870.0 })
    }

    @Test
    fun tvMatchVerifiesTheEnglishFileTitleAndKeepsTheRequestedLanguage() = runBlocking {
        val query = TmdbQuery(TmdbKind.Tv, "Perfect Crown", 2026)
        val localized = JSONObject("""{"id":278573,"name":"21世紀大君夫人","original_name":"21세기 대군부인","first_air_date":"2026-04-10","poster_path":"/zh.jpg"}""")
        val english = JSONObject(localized.toString()).put("name", "Perfect Crown").put("poster_path", "/en.jpg")
        val token = "synthetic-token-for-tests-only-00000000"
        suspend fun find(results: List<JSONObject>, pages: Int = 1): TmdbWork? {
            val requests = mutableListOf<String>()
            val client = TmdbClient { url, _, _ ->
                assertEquals("/3/search/tv", url.path)
                val request = Uri.parse(url.toString())
                assertEquals("2026", request.getQueryParameter("first_air_date_year"))
                assertEquals(query.title, request.getQueryParameter("query"))
                val language = checkNotNull(request.getQueryParameter("language"))
                requests += language
                when (language) {
                    "zh-TW" -> JSONObject().put("results", JSONArray().put(localized))
                    "en-US" -> JSONObject().put("results", JSONArray(results)).put("total_pages", pages)
                    else -> error("Unexpected language")
                }.toString().encodeToByteArray()
            }
            val result = client.match(token, query, "zh-TW")
            assertEquals(listOf("zh-TW", "en-US"), requests)
            return result
        }
        val match = checkNotNull(find(listOf(english)))
        assertEquals(TmdbIdentity(TmdbKind.Tv, 278573), match.identity)
        assertEquals("21世紀大君夫人", match.title)
        assertEquals("/zh.jpg", match.poster)
        assertEquals(null, find(listOf(english, JSONObject(english.toString()).put("id", 20))))
        assertEquals(null, find(listOf(JSONObject(english.toString()).put("id", 20))))
        assertEquals(null, find(listOf(JSONObject(english.toString()).put("first_air_date", "2025-01-01"))))
        assertEquals(null, find(listOf(english), pages = 2))
    }

    @Test
    fun movieMatchPreservesLocalizedArtworkAndVerifiesAnAlternateReleaseYear() = runBlocking {
        val token = "synthetic-token-for-tests-only-00000000"
        val evangelion = TmdbQuery(TmdbKind.Movie, "Evangelion 1.0 You Are (Not) Alone", 2007)
        val client = TmdbClient { url, _, _ ->
            assertEquals("/3/search/movie", url.path)
            val request = Uri.parse(url.toString())
            assertEquals("2007", request.getQueryParameter("primary_release_year"))
            val title = if (request.getQueryParameter("language") == "zh-TW") "福音戰士新劇場版：序"
                else "Evangelion: 1.0 You Are (Not) Alone"
            """{"results":[{"id":15137,"title":"$title","original_title":"ヱヴァンゲリヲン新劇場版：序","release_date":"2007-09-01","poster_path":"/cover.jpg"}]}"""
                .encodeToByteArray()
        }
        assertEquals("福音戰士新劇場版：序", client.match(token, evangelion, "zh-TW")?.title)

        val perfectBlue = TmdbQuery(TmdbKind.Movie, "Perfect Blue", 1997)
        suspend fun find(date: String): TmdbWork? {
            val requests = mutableListOf<Pair<String?, String?>>()
            val releaseClient = TmdbClient { url, _, _ ->
                val request = Uri.parse(url.toString())
                val primaryYear = request.getQueryParameter("primary_release_year")
                val anyYear = request.getQueryParameter("year")
                requests += primaryYear to anyYear
                when {
                    url.path == "/3/movie/10494/release_dates" ->
                        """{"results":[{"iso_3166_1":"CA","release_dates":[{"release_date":"$date"}]}]}"""
                    primaryYear == "1997" -> """{"results":[]}"""
                    anyYear == "1997" ->
                        """{"results":[{"id":10494,"title":"藍色恐懼","original_title":"PERFECT BLUE","release_date":"1998-02-28","poster_path":"/cover.jpg"}]}"""
                    else -> error("Unexpected movie match request")
                }.encodeToByteArray()
            }
            val match = releaseClient.match(token, perfectBlue, "zh-TW")
            assertEquals(listOf("1997" to null, null to "1997", null to null), requests)
            return match
        }
        assertEquals(10494, find("1997-08-05T00:00:00.000Z")?.id)
        assertEquals(null, find("1998-02-28T00:00:00.000Z"))
    }

    @Test
    fun tvMatchUsesExplicitSeasonEvidenceForSameNameAndYearCandidates() = runBlocking {
        val token = "synthetic-token-for-tests-only-00000000"
        val query = TmdbQuery(TmdbKind.Tv, "GARO", 2005, mapOf(0 to 2, 1 to 25))
        val client = TmdbClient { url, _, _ ->
            val tv = { id: Int, title: String ->
                JSONObject().put("id", id).put("name", title).put("original_name", "牙狼＜GARO＞")
                    .put("first_air_date", "2005-10-07").put("poster_path", "/cover.jpg")
            }
            when (url.path) {
                "/3/search/tv" -> {
                    val title = if (Uri.parse(url.toString()).getQueryParameter("language") == "en-US") "GARO" else "牙狼"
                    JSONObject().put("results", JSONArray(listOf(tv(1941, title), tv(300050, title)))).toString()
                }
                "/3/tv/1941" ->
                    """{"seasons":[{"season_number":0,"episode_count":8},{"season_number":1,"episode_count":25}]}"""
                "/3/tv/300050" -> """{"seasons":[{"season_number":1,"episode_count":25}]}"""
                else -> error("Unexpected TV match request")
            }.encodeToByteArray()
        }
        val match = checkNotNull(client.match(token, query, "zh-TW"))
        assertEquals("牙狼", match.title)
        assertEquals(1941, match.id)
        assertEquals(null, client.match(token, query.copy(seasonEpisodes = mapOf(1 to 25)), "zh-TW"))
        assertEquals(null, client.match(token, query.copy(seasonEpisodes = mapOf(0 to 9)), "zh-TW"))
    }

    @Test
    fun seasonEvidenceRepairsTheOldAutomaticRookieCopsLinkAndPreservesManualLinks() = runBlocking {
        val token = "synthetic-token-for-tests-only-00000000"
        val query = TmdbQuery(TmdbKind.Tv, "Rookie Cops", 2022, mapOf(1 to 16))
        val wrong = TmdbWork(239911, TmdbKind.Tv, "Rookie Cops", 2022, "", "/wrong.jpg")
        val client = TmdbClient { url, _, _ ->
            when (url.path) {
                "/3/search/tv" -> {
                    val english = Uri.parse(url.toString()).getQueryParameter("language") == "en-US"
                    val name = if (english) "Rookie Cops" else "警校菜鳥"
                    """{"results":[
                        {"id":239911,"name":"Rookie Cops","original_name":"Rookie Cops","first_air_date":"2022-04-11"},
                        {"id":126484,"name":"$name","original_name":"너와 나의 경찰수업","first_air_date":"2022-01-26","poster_path":"/right.jpg"}
                    ]}"""
                }
                "/3/tv/239911" ->
                    """{"seasons":[{"season_number":1,"episode_count":6},{"season_number":2,"episode_count":8}]}"""
                "/3/tv/126484" -> """{"seasons":[{"season_number":1,"episode_count":16}]}"""
                else -> error("Unexpected TV match request")
            }.encodeToByteArray()
        }
        val replacement = client.correctTvMatch(token, query, "zh-TW", wrong.identity) as TmdbSeriesCheck.Replace
        assertEquals(replacement.work.id, client.match(token, query, "zh-TW")?.id)
        assertEquals(126484, replacement.work.id)
        assertEquals("警校菜鳥", replacement.work.title)
        assertEquals(TmdbSeriesCheck.Confirmed, client.correctTvMatch(token, query, "zh-TW", replacement.work.identity))
        assertEquals(TmdbSeriesCheck.Unresolved,
            client.correctTvMatch(token, query.copy(seasonEpisodes = mapOf(1 to 17)), "zh-TW", wrong.identity))
        WorkspaceFixtureApplication(context).use { fixture ->
            val store = TmdbCatalog(fixture)
            val epoch = TmdbCatalog.revision.value
            assertTrue(store.bindAutomatic("owner", "zh-TW", setOf("auto"), wrong, epoch))
            assertTrue(store.bind("owner", "zh-TW", setOf("manual"), wrong, epoch))
            assertTrue(store.library("owner", "zh-TW").checkedSeriesFiles.isEmpty())
            assertFalse(store.markAutomaticSeriesChecked("owner", setOf("auto", "manual"), wrong.identity, epoch))
            assertFalse(store.bindAutomatic("owner", "zh-TW", setOf("auto", "manual"), replacement.work, epoch,
                replacing = wrong.identity, checkedSeries = true))
            assertTrue(store.bindAutomatic("owner", "zh-TW", setOf("auto"), replacement.work, epoch,
                replacing = wrong.identity, checkedSeries = true))
            val reopened = TmdbCatalog(fixture).library("owner", "en-US")
            assertEquals(setOf("auto"), reopened.checkedSeriesFiles)
            assertEquals(setOf("manual"), reopened.manualFiles)
            assertEquals(wrong.identity, reopened.links["manual"])
            assertEquals(replacement.work.identity, reopened.links["auto"])
            assertFalse(store.markAutomaticSeriesChecked("owner", setOf("auto"), wrong.identity, epoch))
        }
    }

    @Test
    fun mergesRichCreditsKeepsAllArtworkAndScopesSelections() = runBlocking {
        val tv = TmdbIdentity(TmdbKind.Tv, 63639)
        val episodeArt = JSONArray(List(38) { JSONObject().put("file_path", "/episode-$it.jpg") })
        val posters = JSONArray(List(30) { JSONObject().put("file_path", "/poster-$it.jpg") })
        val background = JSONObject().put("file_path", "/an-unlabelled-backdrop.jpg")
        val body = JSONObject("""
            {
              "id":63639,"name":"Test Show","original_name":"Original Show",
              "first_air_date":"2015-12-14","vote_average":8.1,"vote_count":2420,
              "origin_country":["US","CA"],"original_language":"en",
              "created_by":[{"id":4,"name":"A Person"}],
              "aggregate_credits":{
                "crew":[{"id":4,"name":"A Person","jobs":[{"job":"Director"},{"job":"Writer"}]}],
                "cast":[{"id":4,"name":"A Person","order":0,"profile_path":"/person.jpg",
                  "roles":[{"character":"First"},{"character":"Second"},{"character":"First"}]}]
              },
              "content_ratings":{"results":[{"iso_3166_1":"US","rating":"TV-14"}]}
            }
        """).put("images", JSONObject().put("posters", posters).put("backdrops", JSONArray().put(background)))
        val person = JSONObject("""
            {"id":4,"name":"A Person","biography":"Verified fixture biography","birthday":"1980-02-01",
             "combined_credits":{"cast":[{"id":1,"media_type":"movie","title":"A Film","release_date":"2022-01-01","vote_count":6}],
             "crew":[{"id":1,"media_type":"movie","title":"A Film","release_date":"2022-01-01","vote_count":6}]}}
        """)
        val client = TmdbClient { url, authorization, _ ->
            assertTrue(authorization == "synthetic-token-for-tests-only-00000000")
            val params = Uri.parse(url.toString())
            when (url.path) {
                "/3/tv/63639" -> {
                    assertEquals("aggregate_credits,images,content_ratings", params.getQueryParameter("append_to_response"))
                    assertEquals("zh,en,null", params.getQueryParameter("include_image_language"))
                    body
                }
                "/3/person/4" -> {
                    assertEquals("combined_credits", params.getQueryParameter("append_to_response"))
                    person
                }
                "/3/tv/63639/season/2/episode/1/images" -> {
                    assertEquals(null, params.query)
                    JSONObject().put("stills", episodeArt)
                }
                else -> error("Unexpected TMDB request")
            }.toString().encodeToByteArray()
        }
        val token = "synthetic-token-for-tests-only-00000000"
        val details = TmdbDetails.from(tv, client.richDetails(token, tv, "zh-TW"))
        val credit = details.credits.single()
        assertEquals(setOf(TmdbCreditJob.Creator, TmdbCreditJob.Director, TmdbCreditJob.Writer), credit.jobs)
        assertEquals(listOf("First", "Second"), credit.characters)
        assertEquals("/person.jpg", credit.profile)
        assertEquals(30, details.gallery.posters.size)
        assertEquals("/poster-29.jpg", details.gallery.posters.last())
        assertEquals("/an-unlabelled-backdrop.jpg", details.gallery.backdrops.single())
        assertEquals(TmdbCertification("US", "TV-14"), details.certifications.single())
        assertEquals(listOf("A Film (2022)"), TmdbPerson.from(4, client.person(token, 4, "zh-TW")).knownFor)
        assertEquals(38, tmdbImagePaths(client.episodeImages(token, tv, 2, 1), "stills").size)

        WorkspaceFixtureApplication(context).use { fixture ->
            val catalog = TmdbCatalog(fixture)
            val epoch = TmdbCatalog.revision.value
            val base = TmdbWork(tv.id, tv.kind, "Test Show", 2015, "", "/poster-0.jpg")
            assertTrue(catalog.bind("owner-a", "zh-TW", setOf("episode"), base, epoch))
            val pick = TmdbWorkArtwork(TmdbArtChoice("/poster-29.jpg", TmdbArt.Poster),
                TmdbArtChoice("/an-unlabelled-backdrop.jpg", TmdbArt.Backdrop))
            assertTrue(catalog.artwork("owner-a", tv, pick, epoch))
            val documentKey = "work-${tv.key}"
            catalog.saveDocument("owner-a", "zh-TW", documentKey, body, epoch)
            assertTrue(catalog.bind("owner-b", "zh-TW", setOf("other"), base, epoch))
            catalog.saveDocument("owner-b", "zh-TW", documentKey, body, epoch)
            val reopened = TmdbCatalog(fixture)
            assertEquals(pick, reopened.library("owner-a", "en-US").artwork[tv.key])
            assertTrue(reopened.library("owner-b", "zh-TW").artwork.isEmpty())
            assertEquals(null, reopened.document("owner-a", "en-US", documentKey, epoch))
            assertEquals(tv.id, reopened.document("owner-a", "zh-TW", documentKey, epoch)?.optInt("id"))
            reopened.clearCache("owner-a")
            val next = TmdbCatalog.revision.value
            assertEquals(null, reopened.document("owner-a", "zh-TW", documentKey, next))
            assertEquals(tv.id, reopened.document("owner-b", "zh-TW", documentKey, next)?.optInt("id"))
            assertEquals(tv, reopened.library("owner-a", "zh-TW").links["episode"])
            assertTrue(reopened.library("owner-a", "zh-TW").works.isEmpty())
            assertEquals(tv, reopened.library("owner-b", "zh-TW").works["other"]?.identity)
            assertEquals(pick, reopened.library("owner-a", "zh-TW").artwork[tv.key])
            assertFalse(reopened.artwork("owner-a", tv, TmdbWorkArtwork(), epoch))
        }
    }

    @Test
    fun queriesOnlyPublicFieldsAndKeepsBindingsByAccountAndLanguage() = runBlocking {
        WorkspaceFixtureApplication(context).use { fixture ->
            var now = System.currentTimeMillis()
            val store = TmdbCatalog(fixture, packagedToken = "") { now }
            val token = "synthetic-token-for-tests-only-00000000"
            val client = TmdbClient { url, header, _ ->
                assertEquals("https", url.protocol)
                assertEquals("api.themoviedb.org", url.host)
                assertEquals("/3/search/movie", url.path)
                assertEquals(token, header)
                val query = Uri.parse(url.toString())
                assertEquals(setOf("query", "language", "include_adult", "primary_release_year"), query.queryParameterNames)
                assertEquals("The Iron Giant", query.getQueryParameter("query"))
                assertEquals("false", query.getQueryParameter("include_adult"))
                assertEquals("1999", query.getQueryParameter("primary_release_year"))
                """{"results":[{"id":10386,"title":"Iron Giant","adult":false,"poster_path":"/poster.jpg"},{"id":2,"title":"Adult","adult":true}]}"""
                    .encodeToByteArray()
            }
            val match = client.search(token, TmdbKind.Movie, "  The  Iron Giant  ", 1999, "en-US").single()
            store.save(token)
            val epoch = TmdbCatalog.revision.value
            assertEquals(token, store.token())
            val privateDir = File(fixture.noBackupFilesDir, "tmdb")
            assertFalse(File(privateDir, "read-token").readBytes().decodeToString().contains(token))
            assertTrue(store.bind("one", "en-US", setOf("stable"), match, epoch))
            assertEquals(match.id, TmdbCatalog(fixture).library("one", "en-US").works["stable"]?.id)
            assertEquals(match.identity, store.library("one", "zh-TW").links["stable"])
            assertTrue(store.library("one", "zh-TW").works.isEmpty())
            assertTrue(store.library("two", "en-US").links.isEmpty())
            now += 31L * 24 * 60 * 60 * 1000
            assertEquals(match.identity, store.library("one", "en-US").links["stable"])
            assertEquals(match.id, store.library("one", "en-US").works["stable"]?.id)
            assertTrue(store.refresh("one", "zh-TW", match.copy(title = "鐵巨人"), epoch))
            assertEquals("鐵巨人", store.library("one", "zh-TW").works["stable"]?.title)
            assertEquals(match.id, store.library("one", "en-US").works["stable"]?.id)
            store.clear()
            assertFalse(store.hasToken())
            assertTrue(store.library("one", "en-US").links.isEmpty())
            assertFalse(store.bind("one", "en-US", setOf("stable"), match, epoch))
        }
    }

    @Test
    fun packagedCredentialIgnoresLegacyTokenAndRespectsOptOutAndCacheClear() = runBlocking {
        WorkspaceFixtureApplication(context).use { fixture ->
            val application = "synthetic-token-for-tests-only-00000000"
            val custom = "synthetic-personal-for-tests-only-0001"
            val local = TmdbCatalog(fixture, packagedToken = "")
            assertEquals(TmdbCredentialSource.Local, local.credentialSource())
            assertFalse(local.hasApplicationToken)
            assertTrue(local.token() == null)
            local.save(custom)
            assertEquals(TmdbCredentialSource.Custom, local.credentialSource())
            assertTrue(local.token() == custom)

            val store = TmdbCatalog(fixture, packagedToken = application)
            assertTrue(store.applicationTokenEnabled)
            assertEquals(TmdbCredentialSource.Application, store.credentialSource())
            var requests = 0
            val client = TmdbClient { url, authorization, _ ->
                assertEquals("api.themoviedb.org", url.host)
                assertEquals("/3/configuration", url.path)
                assertTrue("Expected the packaged TMDB credential", authorization == application)
                requests++
                """{"images":{"secure_base_url":"https://image.tmdb.org/t/p/","poster_sizes":["w185","w342","w500"]}}"""
                    .encodeToByteArray()
            }
            client.check(checkNotNull(store.token()))
            val epoch = TmdbCatalog.revision.value
            val match = TmdbWork(10386, TmdbKind.Movie, "The Iron Giant", 1999, "", "/poster.jpg")
            assertTrue(store.bind("fixture", "en-US", setOf("movie"), match, epoch))

            store.setApplicationTokenEnabled(false)
            assertFalse(store.bind("fixture", "en-US", setOf("old-request"), match, epoch))
            assertEquals(1, requests)
            assertTrue(store.token() == null)
            val reopened = TmdbCatalog(fixture, packagedToken = application)
            assertFalse(reopened.applicationTokenEnabled)
            assertEquals(TmdbCredentialSource.Local, reopened.credentialSource())
            assertEquals(match.identity, reopened.library("fixture", "en-US").links["movie"])
            reopened.clearCache()
            assertFalse(reopened.applicationTokenEnabled)
            assertEquals(match.identity, reopened.library("fixture", "en-US").links["movie"])
            assertTrue(reopened.library("fixture", "en-US").works.isEmpty())

            reopened.setApplicationTokenEnabled(true)
            assertEquals(TmdbCredentialSource.Application, reopened.credentialSource())
            client.check(checkNotNull(reopened.token()))
            assertEquals(2, requests)
            assertTrue("The local-build credential remains available to local builds", local.token() == custom)
            reopened.clear()
            val cleared = TmdbCatalog(fixture, packagedToken = application)
            assertFalse(cleared.applicationTokenEnabled)
            assertTrue(cleared.token() == null)
            assertTrue(cleared.library("fixture", "en-US").links.isEmpty())
            cleared.setApplicationTokenEnabled(true)
            assertTrue(cleared.token() == application)
        }
    }

    @Test
    fun generalSettingsHaveNoTmdbControls() {
        val overview = Intent(context, SettingsActivity::class.java)
        listOf(overview, settingsIntent(context, SettingsSection.Cleanup)).forEach { intent ->
            launchFixtureActivity(SettingsActivity::class.java, intent).use { screen ->
                screen.onActivity { activity ->
                    val fragment = activity.supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences)
                        as androidx.preference.PreferenceFragmentCompat
                    for (key in listOf("tmdb_online", "tmdb_token", "clear_tmdb_cache", SettingsSection.Tmdb.name)) {
                        assertTrue(fragment.findPreference<androidx.preference.Preference>(key) == null)
                    }
                }
            }
        }
        launchFixtureActivity(SettingsActivity::class.java, settingsIntent(context, SettingsSection.Tmdb)).use { screen ->
            screen.onActivity { activity ->
                val fragment = activity.supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences)
                    as androidx.preference.PreferenceFragmentCompat
                if (context.hasBundledTmdb()) {
                    assertTrue(fragment is WorkspacePreferencesFragment)
                    assertTrue(fragment.findPreference<androidx.preference.SwitchPreferenceCompat>("tmdb_online") == null)
                    assertTrue(fragment.findPreference<androidx.preference.Preference>(SettingsSection.Tmdb.name) == null)
                    assertTrue(fragment.findPreference<androidx.preference.Preference>("tmdb_token") == null)
                } else {
                    assertTrue(fragment is TmdbSettingsFragment)
                    assertTrue(fragment.findPreference<androidx.preference.Preference>("tmdb_token") != null)
                }
            }
        }
    }

    @Test
    fun detailActivityReturnsToTheSameScrolledLibraryBrowse() {
        WorkspaceFixtureApplication(context).use { fixture ->
            fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false)
                .putBoolean(APPEARANCE_THUMBNAILS, false).commit()
            TmdbCatalog(fixture).setApplicationTokenEnabled(false)
            val history = TransferHistory(fixture).apply { activate("library-back-fixture") }
            val owner = checkNotNull(history.verifiedAccountScope())
            val root = Folder("", "Fixture library")
            val files = (1..48).map { number ->
                CloudFile("back-$number", "Continuity $number (2024).mp4", folder = false, parentId = root.id)
            }
            MediaLibraryStore(fixture).edit(owner) {
                it.copy(sources = listOf(LibrarySource(root, files = files)))
            }
            val gateway = object : Gateway {
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                    "init" -> true
                    "files" -> JSONArray(files.map(CloudFile::listingJson))
                    "starred", "events", "watch_history" -> JSONArray()
                    else -> JSONObject()
                }
            }
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
                val model = screen.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(fixture, gateway, CloudPreviews { null }, history) }
                    })["library-back", CloudModel::class.java].also { activity.showFixture(it) }
                }
                await(screen, "signed-in library fixture") { model.signedIn && !model.loading }
                screen.onActivity { model.open(Page.Library) }
                await(screen, "library works are ready") { !model.loading && model.library?.works?.size == files.size }
                val browse = LibraryBrowsePage.Category(LibraryCategory.Unclassified)
                awaitFixtureActivity(LibraryBrowseActivity::class.java) {
                    screen.onActivity { model.openLibraryBrowse(browse) }
                }.use { grid ->
                    await(grid, "the unclassified grid is ready") {
                        list(it).layoutManager is GridLayoutManager && list(it).adapter?.itemCount == files.size &&
                            it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).toolbar.isShown
                    }
                    val parent = grid.onActivity { list(it) }
                    val toolbar = grid.onActivity { it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).toolbar }
                    val parentLayout = grid.onActivity { parent.layoutManager as GridLayoutManager }
                    fun anchor(): Pair<Int, Int> {
                        val first = parentLayout.findFirstVisibleItemPosition()
                        return first to parentLayout.getDecoratedTop(checkNotNull(parentLayout.findViewByPosition(first)))
                    }
                    grid.onActivity { parentLayout.scrollToPositionWithOffset(parentLayout.spanCount * 3, it.dp(12)) }
                    await(grid, "scrolled works are visible") { parentLayout.findFirstVisibleItemPosition() > 0 && !parent.isLayoutRequested }
                    val parentAnchor = grid.onActivity { anchor() }
                    val parentTitle = grid.onActivity { toolbar.title }
                    val route = grid.onActivity { model.location }
                    val task = grid.onActivity { it.taskId }
                    val file = files[files.size / 2]
                    for (useToolbar in listOf(false, true)) {
                        awaitFixtureActivity(LibraryDetailActivity::class.java) {
                            grid.onActivity { model.openLibraryWork(file.id) }
                        }.use { detail ->
                            await(detail, "work detail is in its own Activity") {
                                model.location.libraryFileId == file.id &&
                                    it.findViewById<View>(R.id.library_detail_screen)?.isShown == true
                            }
                            detail.onActivity {
                                assertEquals(task, it.taskId)
                                assertNull(it.findViewById<View>(R.id.workspace_toolbar_layout))
                            }
                            grid.onActivity {
                                assertTrue(parent.isAttachedToWindow && toolbar.isAttachedToWindow)
                                assertSame(parent, list(it))
                                assertEquals(parentTitle, toolbar.title)
                                assertEquals(parentAnchor, anchor())
                            }
                            detail.onActivity {
                                if (useToolbar) assertTrue(it.findViewById<View>(R.id.library_detail_back).performClick())
                                else it.onBackPressedDispatcher.onBackPressed()
                            }
                            await(grid, "return shows the original unclassified grid") {
                                it.hasWindowFocus() && model.location == route && toolbar.isShown
                            }
                        }
                        grid.onActivity {
                            assertSame(parent, list(it))
                            assertEquals(parentTitle, toolbar.title)
                            assertEquals(parentAnchor, anchor())
                        }
                    }
                }
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun publicPostersOpenDetailSeasonsVersionsAndPlayback() {
        val arguments = InstrumentationRegistry.getArguments()
        val run = arguments.getString("tmdbRun").orEmpty()
        val live = arguments.getString("tmdbLive") == "true"
        assumeTrue(context.packageName.endsWith(".qa") && run.matches(Regex("[a-z0-9-]{1,60}")))
        val resources = File(context.cacheDir, "tmdb-public-$run")
        val synthetic = "synthetic-token-for-tests-only-00000000"
        val packagedToken = context.getString(R.string.tmdb_app_read_token).takeIf(::validTmdbToken)
        assumeTrue(live || packagedToken == null || packagedToken == synthetic)
        val token = packagedToken ?: if (live) {
            val once = File(context.cacheDir, "pikpak-tmdb-live-once")
            val secret = try { once.readText().trim() } finally { if (once.exists()) check(once.delete()) }
            check(validTmdbToken(secret))
            secret
        } else synthetic
        val requests = CopyOnWriteArrayList<String>()
        val detailFiles = CopyOnWriteArrayList<String>()
        val responseMode = AtomicInteger()
        val richSeriesStarted = CountDownLatch(1)
        val releaseRichSeries = CountDownLatch(1)
        // The local video fixture changes the process default while its server is open.
        val systemTls = HttpsURLConnection.getDefaultSSLSocketFactory()
        fun readOfficial(url: URL, authorization: String?, limit: Int) =
            tmdbRead(url, authorization, limit) {
                (it.openConnection() as HttpsURLConnection).apply { sslSocketFactory = systemTls }
            }
        val images = mapOf("movie" to 10386, "tv" to 63639).map { (kind, id) ->
            val file = if (kind == "movie") "movie" else "series"
            val result = JSONObject(File(resources, "$kind-search.json").readText()).getJSONArray("results")
                .objects().single { it.optInt("id") == id }
            val details = JSONObject(File(resources, if (kind == "movie") "movie-details.json" else "tv-details.json").readText())
            listOf(checkNotNull(result.stringOrNull("poster_path")) to File(resources, "$file-poster.jpg"),
                checkNotNull(details.stringOrNull("backdrop_path")) to File(resources, "$file-backdrop.jpg"))
        }.flatten().toMap() + (1..2).flatMap { season ->
            JSONObject(File(resources, "series-season-$season.json").readText()).getJSONArray("episodes").objects()
                .filter { it.optInt("episode_number") in 1..2 }.mapNotNull { episode ->
                    val number = episode.getInt("episode_number")
                    episode.stringOrNull("still_path")?.let { it to File(resources, "season-$season-episode-$number.jpg") }
                }
        }.toMap()
        val client = TmdbClient { url, authorization, limit ->
            if (url.host == "image.tmdb.org") {
                check(authorization == null)
                val path = "/" + url.path.substringAfterLast('/')
                if (live) {
                    val original = try {
                        readOfficial(url, null, limit).also { evidence("TMDB_CDN_HTTP_200") }
                    } catch (error: Exception) {
                        if (error is InterruptedIOException && error !is SocketTimeoutException) throw error
                        evidence("TMDB_CDN_UNAVAILABLE ${(error as? TmdbFailure)?.status ?: error.javaClass.simpleName}")
                        null
                    }
                    original ?: checkNotNull(images[path]).readBytes()
                } else checkNotNull(images[path]).readBytes()
            } else {
                check(authorization == token)
                requests += url.path
                if (responseMode.get() != 0) throw TmdbFailure(responseMode.get())
                if (url.path == "/3/tv/63639" && Uri.parse(url.toString()).getQueryParameter("append_to_response") != null) {
                    richSeriesStarted.countDown()
                    check(releaseRichSeries.await(30, TimeUnit.SECONDS))
                }
                if (live) readOfficial(url, authorization, limit) else {
                    val name = when (url.path) {
                        "/3/configuration" -> "configuration.json"
                        "/3/search/movie" -> "movie-search.json"
                        "/3/search/tv" -> "tv-search.json"
                        "/3/movie/10386" -> "movie-details.json"
                        "/3/tv/63639" -> "tv-details.json"
                        "/3/tv/63639/season/1" -> "series-season-1.json"
                        "/3/tv/63639/season/2" -> "series-season-2.json"
                        else -> error("Unexpected public TMDB path")
                    }
                    File(resources, name).readBytes()
                }
            }
        }
        val ids = setOf("qa-iron", "qa-s1e1", "qa-s1e2", "qa-s2e1", "qa-s2e1-alt")
        withNetworkVideo(instrumentation.context) { media, mediaRequests ->
            WorkspaceFixtureApplication(context, File(context.cacheDir, "tmdb-workspace-$run")).use { fixture ->
                fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false)
                    .putBoolean(APPEARANCE_THUMBNAILS, false).commit()
                val history = TransferHistory(fixture).apply { activate("tmdb-public-qa-owner") }
                val owner = checkNotNull(history.verifiedAccountScope())
                val source = Folder("", "QA collection")
                val files = listOf(
                    CloudFile("qa-iron", "The Iron Giant (1999).mp4", false, parentId = ""),
                    CloudFile("qa-s1e1", "The Expanse S01E01 1080p.mp4", false, parentId = ""),
                    CloudFile("qa-s1e2", "The Expanse S01E02 1080p.mp4", false, parentId = ""),
                    CloudFile("qa-s2e1", "The Expanse S02E01 1080p.mp4", false, parentId = ""),
                    CloudFile("qa-s2e1-alt", "The Expanse S02E01 720p.mp4", false, parentId = ""),
                )
                val catalog = MediaLibraryStore(fixture)
                catalog.edit(owner) { it.copy(sources = listOf(LibrarySource(source, files = files))) }
                val tmdb = TmdbCatalog(fixture)
                tmdb.setApplicationTokenEnabled(false)
                val gateway = object : Gateway {
                    override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                        "init" -> true
                        "info" -> {
                            val id = args.toMap()["id"]
                            files.firstOrNull { it.id == id }?.let { file ->
                                detailFiles += file.id
                                val video = when (file.id) {
                                    "qa-iron" -> JSONObject().put("width", 64).put("height", 64).put("video_codec", "h264")
                                    "qa-s2e1" -> JSONObject().put("width", 1920).put("height", 1080).put("video_codec", "h264")
                                    "qa-s2e1-alt" -> JSONObject().put("width", 1280).put("height", 720).put("video_codec", "hevc")
                                    else -> null
                                }
                                file.listingJson().put("modified_time", "2026-12-01T00:00:00Z").apply {
                                    if (video != null) put("medias", JSONArray().put(JSONObject().put("is_origin", true).put("video", video)))
                                }
                            }
                                ?: JSONObject().put("id", "").put("name", source.name).put("kind", "drive#folder")
                        }
                        "files" -> JSONArray(files.map(CloudFile::listingJson))
                        "links" -> JSONObject().put("play", JSONArray().put(JSONObject().put("available", true)
                            .put("is_original", args.toMap()["id"] == "qa-iron")
                            .put("label", "fixture").put("url", media.toString())))
                        "account" -> JSONObject()
                        "starred", "events", "watch_history" -> JSONArray()
                        else -> JSONObject()
                    }
                }
                val app = context.applicationContext as DroidApplication
                val callback = object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityPreCreated(activity: Activity, state: Bundle?) {
                        if (activity is MainActivity && activity.intent.getStringExtra("tmdbFixture") == run) {
                            activity.fixtureCloudModel = ViewModelProvider(activity, viewModelFactory {
                                initializer { CloudModel(fixture, gateway, CloudPreviews { null }, history, tmdbClient = client) }
                            })["tmdb-fixture", CloudModel::class.java]
                        }
                        if (activity is PlaybackActivity && activity.intent.getStringExtra("id") in ids) {
                            activity.fixturePlayback = PlaybackActivity.Fixture(fixture, gateway)
                            activity.intent.putExtra("playbackAccountScope", owner)
                        }
                    }
                    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                    override fun onActivityStarted(activity: Activity) = Unit
                    override fun onActivityResumed(activity: Activity) = Unit
                    override fun onActivityPaused(activity: Activity) = Unit
                    override fun onActivityStopped(activity: Activity) = Unit
                    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                    override fun onActivityDestroyed(activity: Activity) = Unit
                }
                instrumentation.runOnMainSync { app.registerActivityLifecycleCallbacks(callback) }
                try {
                    launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)
                        .putExtra("tmdbFixture", run)).use { screen ->
                        val model = screen.onActivity { checkNotNull(it.fixtureCloudModel) }
                        assertEquals(null, app.activeCloudModel)
                        await(screen, "signed into the synthetic library owner") { model.signedIn && !model.loading }
                        screen.onActivity { it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).setDrawerOpen(true, false) }
                        val libraryTitle = screen.onActivity { it.getString(R.string.library_title) }
                        revealDrawerItem(screen, libraryTitle)
                        screen.onActivity { check(checkNotNull(it.fixtureDrawer().fixtureItem(libraryTitle)).performClick()) }
                        await(screen, "two works in the poster grid") {
                            model.library?.works?.size == 2 && !model.loading && list(it).layoutManager is GridLayoutManager &&
                                !it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).isExpandable
                        }
                        val priorLightStatusBar = screen.onActivity {
                            val bars = WindowCompat.getInsetsController(it.window, it.window.decorView)
                            bars.isAppearanceLightStatusBars.also { _ -> bars.isAppearanceLightStatusBars = true }
                        }
                        openWorkDetails(screen, "qa-iron").use { detail ->
                            await(detail, "local movie details without a token") {
                                model.location.libraryFileId == "qa-iron" && label(it, it.getString(R.string.library_play)) != null &&
                                    model.library?.tmdb?.isEmpty() == true
                            }
                            await(detail, "local movie source specs are shown") { label(it, "H.264") != null && label(it, "64 × 64") != null }
                            assertEquals(listOf("qa-iron"), detailFiles.toList())
                            edgeGeometry(detail, "movie-unmatched")
                            capture(detail, run, "movie-local")
                            assertTrue(requests.isEmpty())
                            detail.onActivity { check(it.findViewById<View>(R.id.library_detail_back).performClick()) }
                        }
                        await(screen, "local wall restored before enabling TMDB") {
                            model.location.libraryFileId == null && list(it).layoutManager is GridLayoutManager
                        }
                        if (packagedToken != null) tmdb.setApplicationTokenEnabled(true) else tmdb.save(token)
                        val expectedSource = if (packagedToken != null) TmdbCredentialSource.Application else TmdbCredentialSource.Custom
                        assertEquals(expectedSource, tmdb.credentialSource())
                        if (live) evidence("TMDB_ANDROID_CREDENTIAL_SOURCE $expectedSource")
                        runBlocking { client.check(checkNotNull(tmdb.token())) }
                        if (live) evidence("TMDB_ANDROID_CONFIGURATION_OK")
                        await(screen, "both parsed works automatically acquire details while on the wall") {
                            model.location.libraryFileId == null &&
                                list(it).layoutManager is GridLayoutManager &&
                                listOf("qa-iron" to 10386, "qa-s1e1" to 63639).all { (fileId, expected) ->
                                    model.library?.tmdb?.get(fileId)?.let { it.id == expected && it.detailsLoaded } == true
                                }
                        }
                        val movieMatch = checkNotNull(screen.onActivity { model.library?.tmdb?.get("qa-iron") })
                        val seriesMatch = checkNotNull(screen.onActivity { model.library?.tmdb?.get("qa-s1e1") })
                        val moviePoster = checkNotNull(movieMatch.poster)
                        val seriesPoster = checkNotNull(seriesMatch.poster)
                        assertTrue("The two works provide different art", moviePoster != seriesPoster)
                        wallArtwork(screen, mapOf("qa-iron" to moviePoster, "qa-s1e1" to seriesPoster))
                        if (live) evidence("TMDB_ANDROID_AUTOMATIC_POSTERS_OK 10386 63639")
                        openWorkDetails(screen, "qa-iron").use { detail ->
                            await(detail, "matched movie detail stays linked to the parsed film") {
                                model.location.libraryFileId == "qa-iron" &&
                                    model.library?.tmdb?.get("qa-iron")?.backdrop != null &&
                                    label(it, it.getString(R.string.library_play)) != null
                            }
                            artworkPaths(detail, "portrait movie header", setOf(moviePoster))
                            play(detail, R.string.library_play, "qa-iron", checkpoint = 24_000)
                            await(detail, "movie exposes its real local checkpoint") {
                                model.library?.history?.get("qa-iron")?.resumeMs?.let { position -> position >= 24_000 } == true &&
                                    label(it, it.getString(R.string.library_continue)) != null
                            }
                            await(detail, "the original Media3 input contributes the 80-second file duration") {
                                label(it, it.getString(R.string.library_format_duration, elapsedPlaybackTime(80_000))) != null
                            }
                            assertTrue(WatchHistory(fixture).legacyPosition(owner, "qa-iron") >= 24_000)
                            assertTrue(WatchHistory(fixture).cached(null).isEmpty())
                            assertTrue(detail.onActivity { label(it, it.getString(R.string.library_available_versions)) == null })
                            edgeGeometry(detail, "movie")
                            capture(detail, run, "movie")
                            detail.onActivity { check(it.findViewById<View>(R.id.library_detail_more).performClick()) }
                            await(detail, "detail menu preserves original refresh action") {
                                control(it, it.getString(R.string.ui_refresh)) != null &&
                                    control(it, it.getString(R.string.tmdb_correct_match)) != null &&
                                    control(it, it.getString(R.string.tmdb_change_artwork)) != null
                            }
                            val detailDisplay = detail.onActivity { checkNotNull(it.display).displayId }
                            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation
                                .executeShellCommand("input -d $detailDisplay keyevent KEYCODE_BACK")).use { it.readBytes() }
                            await(detail, "closing the overflow retains the detail") {
                                model.location.libraryFileId == "qa-iron" && control(it, it.getString(R.string.ui_refresh)) == null
                            }
                            tapRow(detail, detail.onActivity { it.getString(R.string.library_film_file) })
                            await(detail, "film file shows the original filename and location action") {
                                control(it, "The Iron Giant (1999).mp4") != null &&
                                    (it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet)
                                        ?.actions?.any { choice -> choice.title == it.getString(R.string.search_show_in_folder) } == true
                            }
                            detail.onActivity {
                                (it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet).dismissNow()
                            }
                            detail.onActivity { check(it.findViewById<View>(R.id.library_detail_back).performClick()) }
                        }
                        await(screen, "detail Up restores poster grid, toolbar and incoming status-bar appearance") {
                            val workspace = it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout)
                            model.location.libraryFileId == null && list(it).layoutManager is GridLayoutManager &&
                                workspace.toolbar.isShown && workspace.toolbar.height > 0 &&
                                WindowCompat.getInsetsController(it.window, it.window.decorView).isAppearanceLightStatusBars
                        }
                        screen.onActivity {
                            WindowCompat.getInsetsController(it.window, it.window.decorView).isAppearanceLightStatusBars = priorLightStatusBar
                        }
                        val started = SystemClock.elapsedRealtime()
                        openWorkDetails(screen, "qa-s1e1").use { detail ->
                            try {
                                check(richSeriesStarted.await(5, TimeUnit.SECONDS))
                                await(detail, "local title, play and Back render before rich metadata") {
                                    val hero = (list(it).adapter as WorkspaceAdapter).previewRows(0)
                                    model.libraryRichLoading && model.libraryRichDetails == null &&
                                        it.findViewById<View>(R.id.library_detail_back).isShown &&
                                        list(it).findViewHolderForAdapterPosition(0) is LibraryWorkHeroHolder &&
                                        hero.any { row -> row.libraryPlaceholder }
                                }
                                evidence("DETAIL_UI_WHILE_RICH_HELD ${SystemClock.elapsedRealtime() - started}ms")
                                await(detail, "season one names are visible while rich metadata is still held") {
                                    model.libraryRichLoading && model.libraryRichDetails == null &&
                                        model.libraryEpisodeNames[1]?.let { name -> label(it, name) != null } == true
                                }
                                capture(detail, run, "detail-loading")
                            } finally {
                                releaseRichSeries.countDown()
                            }
                            await(detail, "rich details replace loading rows") {
                                model.libraryRichDetails != null && !model.libraryRichLoading &&
                                    (list(it).adapter as WorkspaceAdapter).previewRows(0).none { row -> row.libraryPlaceholder }
                            }
                            val firstEpisode = checkNotNull(detail.onActivity { model.libraryEpisodeNames[1] })
                            await(detail, "season one shows both owned episodes side by side") { activity ->
                                val first = label(activity, firstEpisode)
                                val second = model.libraryEpisodeNames[2]?.let { label(activity, it) }
                                val firstBounds = Rect()
                                val secondBounds = Rect()
                                first?.getGlobalVisibleRect(firstBounds) == true &&
                                    second?.getGlobalVisibleRect(secondBounds) == true &&
                                    firstBounds.left != secondBounds.left &&
                                    kotlin.math.abs(firstBounds.top - secondBounds.top) <= activity.dp(3)
                            }
                            val seasonArt = detail.onActivity {
                                (1..2).map { number -> checkNotNull(model.libraryEpisodes[number]?.still) }.toSet()
                            }
                            assertEquals(2, seasonArt.size)
                            artworkPaths(detail, "portrait series header and both first-season stills", seasonArt + seriesPoster)
                            edgeGeometry(detail, "season-one")
                            assertTrue(detail.onActivity { label(it, "H.264") == null && label(it, "HEVC") == null })
                            capture(detail, run, "season-one")
                            val firstInsets = detail.onActivity { activity ->
                                val recycler = list(activity)
                                val oldPadding = recycler.paddingBottom
                                recycler.setPadding(recycler.paddingLeft, recycler.paddingTop, recycler.paddingRight, activity.dp(670))
                                oldPadding
                            }
                            try {
                                await(detail, "detail list can scroll in the shortened viewport fixture") { list(it).canScrollVertically(1) }
                                detail.onActivity { list(it).scrollBy(0, it.dp(382)) }
                                await(detail, "back control remains available after the artwork scrolls away") {
                                    val backButton = it.findViewById<View>(R.id.library_detail_back)
                                    val artwork = it.findViewById<View>(R.id.library_detail_artwork)
                                    val imageTop = artwork?.let { image -> IntArray(2).also(image::getLocationOnScreen)[1] }
                                    backButton.isShown && list(it).canScrollVertically(-1) && (imageTop == null || imageTop < 0)
                                }
                            } finally {
                                detail.onActivity { activity ->
                                    val recycler = list(activity)
                                    recycler.setPadding(recycler.paddingLeft, recycler.paddingTop, recycler.paddingRight, firstInsets)
                                    recycler.scrollToPosition(0)
                                }
                            }
                            expectPlayback("qa-s1e1", checkpoint = 14_000) { tapRow(detail, firstEpisode) }
                            await(detail, "season one records a checkpoint") {
                                it.hasWindowFocus() && model.library?.history?.get("qa-s1e1")?.resumeMs?.let { p -> p >= 14_000 } == true
                            }
                            tapRow(detail, detail.onActivity { it.getString(R.string.screen_season_value, 2) })
                            await(detail, "season two has its matching episode title") {
                                model.librarySeason == 2 &&
                                    model.libraryEpisodeNames[1]?.let { name -> label(it, name) != null } == true
                            }
                            await(detail, "season two shows two versions") { activity ->
                                val versions = activity.resources.getQuantityString(R.plurals.library_versions, 2, 2)
                                list(activity).allViews.filterIsInstance<TextView>().any { it.text.toString().contains(versions) }
                            }
                            artwork(detail, "series header and episode still", images = 2)
                            tapRow(detail, detail.onActivity { it.getString(R.string.library_all_episodes) })
                            await(detail, "the full selected season lists only owned episodes") {
                                val sheet = it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
                                sheet?.actions?.singleOrNull()?.title == model.libraryEpisodeNames[1]
                            }
                            detail.onActivity {
                                (it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet).dismissNow()
                            }
                            assertTrue(detail.onActivity { list(it).allViews.none { view ->
                                view is TextView && view.text.toString().startsWith(it.getString(R.string.screen_episode_value, 3))
                            } })
                            val episode = checkNotNull(detail.onActivity { model.libraryEpisodeNames[1] })
                            expectPlayback("qa-s2e1", checkpoint = 18_000) { tapRow(detail, episode) }
                            await(detail, "episode playback returns to season two") { it.hasWindowFocus() && model.librarySeason == 2 }
                            val episodeMenu = detail.onActivity { it.getString(R.string.ui_item_actions, episode) }
                            fun openEpisodeOptions() {
                                await(detail, "season two episode actions") { activity ->
                                    list(activity).allViews.any { it.isShown && it.contentDescription == episodeMenu }
                                }
                                detail.onActivity { activity ->
                                    check(list(activity).allViews.first { it.isShown && it.contentDescription == episodeMenu }.performClick())
                                }
                            }
                            if (live) {
                                openEpisodeOptions()
                                tapChoice(detail, R.string.tmdb_episode_images)
                                checkEpisodeGallery(detail, run)
                            }
                            expectPlayback("qa-s2e1-alt", checkpoint = 36_000) {
                                openEpisodeOptions()
                                tapChoice(detail, "The Expanse S02E01 720p.mp4")
                                tapChoice(detail, R.string.screen_play_version)
                            }
                            await(detail, "the latest played version wins across both seasons and both versions") {
                                val work = model.library?.workContaining("qa-s1e1")
                                val resume = work?.let { workItem -> model.library?.resumeFor(workItem.media) }
                                it.hasWindowFocus() && resume?.fileId == "qa-s2e1-alt" && resume.resumeMs >= 36_000
                            }
                            await(detail, "source specs follow the newest 720p version without a transcoded track record") {
                                label(it, "720p") != null && label(it, "HEVC") != null &&
                                    label(it, "1080p") == null &&
                                    label(it, it.getString(R.string.library_format_duration, elapsedPlaybackTime(80_000))) == null
                            }
                            edgeGeometry(detail, "season-two")
                            capture(detail, run, "series")
                            detail.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                        }
                        await(screen, "back restores both poster cards and dismisses detail") {
                            model.location.libraryFileId == null && list(it).layoutManager is GridLayoutManager &&
                                it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).toolbar.isShown &&
                                it.findViewById<View>(R.id.library_detail_screen) == null &&
                                it.window.decorView.allViews.filterIsInstance<TextView>().none { view ->
                                    view.isShown && view.text.toString() == it.getString(R.string.library_available_episodes)
                                }
                        }
                        screen.onActivity { activity ->
                            val adapter = list(activity).adapter as WorkspaceAdapter
                            val rows = adapter.previewRows(0)
                            val films = rows.indexOfFirst { it.section && it.title == activity.getString(R.string.library_films) }
                            val shows = rows.indexOfFirst { it.section && it.title == activity.getString(R.string.library_series) }
                            val filmCard = rows.indexOfFirst { it.fileId == "qa-iron" }
                            val seriesCard = rows.indexOfFirst { it.fileId == "qa-s1e1" }
                            assertTrue(films >= 0 && films < filmCard && filmCard < shows && shows < seriesCard)
                        }
                        wallArtwork(screen, mapOf("qa-iron" to moviePoster, "qa-s1e1" to seriesPoster))
                        screen.onActivity { list(it).scrollToPosition(0) }
                        await(screen, "continue shelf is first on return") {
                            (list(it).adapter as WorkspaceAdapter).previewRows(0).firstOrNull()?.title ==
                                it.getString(R.string.library_continue) && label(it, it.getString(R.string.library_continue)) != null
                        }
                        capture(screen, run, "wall")
                        openWorkDetails(screen, "qa-s1e1").use { detail ->
                            await(detail, "the recently watched season is selected when reopening the work") {
                                model.librarySeason == 2 &&
                                    model.libraryEpisodeNames[1]?.let { name -> label(it, name) != null } == true
                            }
                            play(detail, null, "qa-s2e1-alt", expectedResume = 36_000)
                            await(detail, "alternate version returns to the same season") { it.hasWindowFocus() && model.librarySeason == 2 }
                            detail.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                        }
                        await(screen, "back to poster wall after S02E01") { model.location.libraryFileId == null }
                        openWorkDetails(screen, "qa-iron").use { detail ->
                            play(detail, R.string.library_continue, "qa-iron", expectedResume = 24_000)
                            await(detail, "film playback returns to details") { it.hasWindowFocus() && model.location.libraryFileId == "qa-iron" }
                        }
                        await(screen, "the newest series episode survives a different work taking over the queue") {
                            val data = model.library
                            val series = data?.workContaining("qa-s1e1")
                            series != null && data.resumeFor(series.media)?.fileId == "qa-s2e1-alt"
                        }
                        assertTrue(mediaRequests.get() >= 6)
                        assertEquals(null, app.activeCloudModel)
                        assertTrue(requests.containsAll(listOf("/3/search/movie", "/3/search/tv",
                            "/3/tv/63639/season/1", "/3/tv/63639/season/2")))

                        responseMode.set(429)
                        val rateLimited = runBlocking {
                            runCatching { client.check(checkNotNull(tmdb.token())) }.exceptionOrNull()
                        }
                        assertEquals(429, (rateLimited as? TmdbFailure)?.status)
                        val reads = requests.size
                        val cooldown = runBlocking {
                            runCatching { client.check(checkNotNull(tmdb.token())) }.exceptionOrNull()
                        }
                        assertEquals(429, (cooldown as? TmdbFailure)?.status)
                        assertEquals(reads, requests.size)
                        assertEquals(10386, screen.onActivity { model.library?.tmdb?.get("qa-iron")?.id })
                        screen.onActivity {
                            history.activate("tmdb-public-qa-other")
                            val next = checkNotNull(history.verifiedAccountScope())
                            catalog.edit(next) { it.copy(sources = listOf(LibrarySource(source, files = files))) }
                            it.lifecycleScope.launch { model.reloadLibraryMetadata() }
                        }
                        await(screen, "the other account cannot see old metadata") {
                            model.library?.owner != owner && model.library?.tmdb?.isEmpty() == true
                        }
                    }
                } finally {
                    releaseRichSeries.countDown()
                    instrumentation.runOnMainSync { app.unregisterActivityLifecycleCallbacks(callback) }
                    tmdb.clear()
                }
            }
        }
    }

    private fun play(screen: FixtureActivity<LibraryDetailActivity>, button: Int?, mediaId: String, checkpoint: Long? = null,
                     expectedResume: Long? = null) {
        expectPlayback(mediaId, checkpoint, expectedResume) {
            if (button != null) tapRow(screen, screen.onActivity { it.getString(button) })
            else {
                val label = screen.onActivity { activity ->
                    list(activity).allViews.filterIsInstance<TextView>().map { it.text.toString() }
                        .first { it.startsWith(activity.getString(R.string.library_continue_part, "").trim()) }
                }
                tapRow(screen, label)
            }
        }
    }

    private fun expectPlayback(mediaId: String, checkpoint: Long? = null, expectedResume: Long? = null, open: () -> Unit) {
        awaitFixtureActivity(PlaybackActivity::class.java, launch = open).use { player ->
            val limit = SystemClock.elapsedRealtime() + 12_000
            var seek = false
            while (SystemClock.elapsedRealtime() < limit) {
                if (player.onActivity {
                    if (it.intent.getStringExtra("id") != mediaId || it.miniPlayer.playbackState != Player.STATE_READY) return@onActivity false
                    if (checkpoint != null && !seek) {
                        if (!it.miniPlayer.isPlaying) return@onActivity false
                        it.miniPlayer.seekTo(checkpoint)
                        seek = true
                        return@onActivity false
                    }
                    if (checkpoint != null && it.miniPlayer.currentPosition < checkpoint) return@onActivity false
                    if (checkpoint != null) it.miniPlayer.pause()
                    if (expectedResume != null) {
                        assertTrue("Resume intent carried the saved checkpoint",
                            it.intent.getLongExtra("watchPosition", 0L) in expectedResume..expectedResume + 3_000)
                        assertTrue("Media3 resumed at the saved position", it.miniPlayer.currentPosition >= expectedResume - 1_000)
                    }
                    true
                }) return
                SystemClock.sleep(50)
            }
            error("Media3 did not become ready for the expected fixture")
        }
    }

    private fun list(activity: Activity): RecyclerView = activity.findViewById(R.id.workspace_list)

    private fun label(activity: Activity, title: String) =
        list(activity).allViews.filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == title }

    private fun tapRow(screen: FixtureActivity<LibraryDetailActivity>, title: String) {
        if (screen.onActivity { label(it, title) == null }) screen.onActivity {
            list(it).scrollToPosition(checkNotNull(list(it).adapter).itemCount - 1)
        }
        await(screen, "visible row $title") { label(it, title) != null }
        screen.onActivity { activity ->
            check(generateSequence<View>(checkNotNull(label(activity, title))) { it.parent as? View }
                .first(View::isClickable).performClick())
        }
    }

    private fun control(activity: Activity, title: String): TextView? =
        WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it !== activity.window.decorView && it.display?.displayId == activity.display?.displayId }
            .flatMap { it.allViews }.filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == title }

    private fun candidateList(activity: LibraryDetailActivity): ListView? =
        activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG)?.view?.findViewById(R.id.cloud_sheet_actions)

    private fun checkEpisodeGallery(screen: FixtureActivity<LibraryDetailActivity>, run: String) {
        fun pager(activity: LibraryDetailActivity): RecyclerView? = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it !== activity.window.decorView && it.display?.displayId == activity.display?.displayId }
            .flatMap { it.allViews }.filterIsInstance<RecyclerView>()
            .firstOrNull { it.isShown && (it.adapter?.itemCount ?: 0) > 1 && it.layoutManager?.canScrollHorizontally() == true }
        fun shownImage(activity: LibraryDetailActivity, index: Int): TmdbPosterView? =
            (pager(activity)?.layoutManager?.findViewByPosition(index) as? TmdbPosterView)
                ?.takeIf { it.isShown && it.renderedPoster != null }

        await(screen, "first real episode still", 18_000) { shownImage(it, 0) != null }
        val first = screen.onActivity { checkNotNull(shownImage(it, 0)?.renderedPoster) }
        screen.onActivity { checkNotNull(pager(it)).smoothScrollToPosition(1) }
        await(screen, "a second distinct episode still", 18_000) {
            val next = shownImage(it, 1)?.renderedPoster
            next != null && next.path != first.path && pager(it)?.scrollState == RecyclerView.SCROLL_STATE_IDLE
        }
        capture(screen, run, "episode-stills") { checkNotNull(pager(it)).rootView }
        evidence("TMDB_ANDROID_EPISODE_GALLERY_OK")
        screen.onActivity { activity ->
            check(checkNotNull(control(activity, activity.getString(R.string.ui_done))).performClick())
        }
    }

    private fun tapChoice(screen: FixtureActivity<LibraryDetailActivity>, id: Int) {
        tapChoice(screen, screen.onActivity { it.getString(id) })
    }

    private fun tapChoice(screen: FixtureActivity<LibraryDetailActivity>, title: String) {
        await(screen, "visible choice $title") { candidateList(it)?.childCount?.let { count -> count > 0 } == true }
        screen.onActivity {
            val list = checkNotNull(candidateList(it))
            val at = (0 until list.count).first { index -> (list.getItemAtPosition(index) as Choice).title == title }
            check(list.performItemClick(list.getChildAt(at - list.firstVisiblePosition), at, list.adapter.getItemId(at)))
        }
    }

    private fun wallCard(activity: MainActivity, id: String): View? =
        list(activity).allViews.firstOrNull { it.isShown && it.getTag(R.id.workspace_list) == id }

    private fun scrollToWallWork(screen: FixtureActivity<MainActivity>, id: String) {
        screen.onActivity {
            val rows = (list(it).adapter as WorkspaceAdapter).previewRows(0)
            val row = rows.indexOfFirst { row -> row.fileId == id }
            check(row >= 0)
            list(it).scrollToPosition(row)
        }
    }

    private fun openWorkDetails(screen: FixtureActivity<MainActivity>, id: String): FixtureActivity<LibraryDetailActivity> =
        awaitFixtureActivity(LibraryDetailActivity::class.java) { tapWallWork(screen, id) }

    private fun tapWallWork(screen: FixtureActivity<MainActivity>, id: String) {
        scrollToWallWork(screen, id)
        await(screen, "visible poster card for $id") { wallCard(it, id)?.getGlobalVisibleRect(Rect()) == true }
        screen.onActivity { check(checkNotNull(wallCard(it, id)).performClick()) }
    }

    private fun wallArtwork(screen: FixtureActivity<MainActivity>, paths: Map<String, String>) {
        paths.forEach { (id, path) ->
            scrollToWallWork(screen, id)
            await(screen, "decoded TMDB poster for $id", 18_000) { activity ->
                wallCard(activity, id)?.allViews?.filterIsInstance<TmdbPosterView>()?.singleOrNull()?.let { view ->
                    view.renderedPoster?.type == TmdbArt.Poster && view.renderedPoster?.path == path &&
                        view.drawable != null && view.getGlobalVisibleRect(Rect())
                } == true
            }
        }
    }

    private fun artworkPaths(screen: FixtureActivity<LibraryDetailActivity>, what: String, paths: Set<String>) =
        await(screen, what, 18_000) {
            val decoded = list(it).allViews.filterIsInstance<TmdbPosterView>().mapNotNull { image ->
                image.renderedPoster?.path?.takeIf {
                    image.drawable != null && image.alpha == 1f && image.getGlobalVisibleRect(Rect())
                }
            }.toSet()
            decoded.containsAll(paths)
        }

    private fun artwork(screen: FixtureActivity<LibraryDetailActivity>, what: String, images: Int = 1) = await(screen, what, 18_000) {
        list(it).allViews.filterIsInstance<TmdbPosterView>().count { image ->
            image.isShown && image.drawable != null && image.alpha == 1f
        } >= images
    }

    private fun edgeGeometry(screen: FixtureActivity<LibraryDetailActivity>, label: String) {
        val proof = screen.onActivity { activity ->
            val detail = activity.findViewById<LibraryDetailLayout>(R.id.library_detail_screen)
            val hero = activity.findViewById<View>(R.id.library_detail_artwork)
            val back = detail.findViewById<View>(R.id.library_detail_back)
            val more = detail.findViewById<View>(R.id.library_detail_more)
            val bounds = IntArray(2).also(hero::getLocationOnScreen)
            val controls = IntArray(2).also(back::getLocationOnScreen)
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(detail))
            val safe = insets.getInsets(libraryDetailSafeInsets)
            assertEquals(listOf(0, 0), bounds.toList())
            assertEquals(activity.window.decorView.width, hero.width)
            val landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            assertTrue(hero.height >= activity.dp(if (landscape) 140 else 300))
            assertTrue(back.isShown && more.isShown && back.width >= activity.controlTouchSize)
            assertTrue(controls[0] >= safe.left + activity.dp(14) && controls[1] >= safe.top + activity.dp(6))
            assertNull(activity.findViewById<View>(R.id.workspace_toolbar_layout))
            assertFalse(WindowCompat.getInsetsController(activity.window, detail).isAppearanceLightStatusBars)
            "LIBRARY_EDGE $label x=${bounds[0]} y=${bounds[1]} w=${hero.width} h=${hero.height} " +
                "statusVisible=${insets.isVisible(WindowInsetsCompat.Type.statusBars())} safe=$safe back=${controls.toList()}"
        }
        evidence(proof)
    }

    private fun <A : Activity> capture(screen: FixtureActivity<A>, run: String, part: String,
        content: (A) -> View = {
            it.findViewById<View>(R.id.library_detail_screen)
                ?: it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout)
        }) {
        val frame = CountDownLatch(1)
        screen.onActivity { android.view.Choreographer.getInstance().postFrameCallback { frame.countDown() } }
        check(frame.await(3, TimeUnit.SECONDS))
        screen.onActivity {
            val root = content(it)
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            File(context.cacheDir, "tmdb-$run-$part.png").outputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
            bitmap.recycle()
        }
    }

    private fun evidence(message: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$message\n") })
    }

    private fun <A : Activity> await(screen: FixtureActivity<A>, what: String, timeout: Long = 12_000,
                      condition: (A) -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + timeout
        do {
            if (screen.onActivity(condition)) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < limit)
        assertTrue(what, screen.onActivity(condition))
    }
}
