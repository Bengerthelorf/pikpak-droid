package com.snaix.pikpak

import android.app.job.JobScheduler
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentLinkedQueue

class MediaLibraryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun completeSnapshotsAreQuietFirstAndDeduplicateRenamesMovesAndOverlaps() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val store = MediaLibraryStore(fixture)
            val alpha = LibrarySource(Folder("a", "Test A"), follow = true)
            val beta = LibrarySource(Folder("b", "Test B"), follow = true)
            val initial = CloudFile("known", "Sea S01E01.mkv", false, parentId = "a")
            val fresh = CloudFile("fresh", "Sea S01E02.mkv", false, parentId = "b")
            fun read() = store.read("one")
            fun apply(a: List<CloudFile>, b: List<CloudFile>, expected: List<LibrarySource> = read().sources) =
                store.apply("one", expected, mapOf("a" to LibrarySnapshot(alpha.folder, a), "b" to LibrarySnapshot(beta.folder, b)))
            store.edit("one") { it.copy(sources = listOf(alpha, beta)) }
            assertTrue(apply(listOf(initial), emptyList()).isEmpty())
            assertTrue(read().sources.all(LibrarySource::baseline))

            val renamed = initial.copy(name = "Renamed S01E01.mkv", parentId = "b")
            val notice = apply(listOf(fresh), listOf(renamed, fresh)).single()
            assertEquals(1, notice.count)
            assertEquals("a", notice.source)
            assertTrue(apply(emptyList(), listOf(renamed, fresh)).isEmpty())
            assertTrue(apply(emptyList(), emptyList()).isEmpty())
            assertTrue(apply(listOf(initial), listOf(fresh)).isEmpty())

            val stale = read().sources
            store.edit("one") { it.copy(sources = listOf(it.sources[0].copy(follow = false, revision = "disabled"), it.sources[1])) }
            assertTrue(apply(listOf(initial, initial.copy(id = "later")), listOf(fresh), stale).isEmpty())
            assertFalse(read().seen.contains("later"))
            assertTrue(store.read("two").seen.isEmpty())

            store.edit("one") { it.copy(sources = listOf(it.sources[0].copy(follow = true, baseline = false, revision = "new"), it.sources[1])) }
            val missed = initial.copy(id = "while-disabled")
            assertTrue(apply(listOf(initial, missed), listOf(fresh)).isEmpty())
            assertTrue(read().seen.contains("while-disabled"))
        }
    }

    @Test fun recursiveSnapshotsFlagBrokenOrPartialTreesAndKeepOriginalIds() = runBlocking {
        val folder = Folder("root", "Test")
        val parents = mutableListOf<String>()
        suspend fun snapshot(read: suspend (String) -> List<CloudFile>?) = scanLibraryFileTree(folder, readCached = read)
        val scanned = snapshot { parent ->
            parents += parent
            when (parent) {
                "root" -> listOf(CloudFile("season", "Season One", true), CloudFile("movie", "Sea (2024).mkv", false))
                else -> listOf(CloudFile("episode", "Sea S01E01 1080p.mkv", false))
            }
        }
        assertEquals(listOf("root", "season"), parents)
        assertEquals(listOf("movie", "episode"), scanned.snapshot.files.map { it.id })
        assertEquals("season", scanned.snapshot.files.last().parentId)
        assertEquals(mapOf("season" to "root"), scanned.snapshot.folderParents)
        assertTrue(scanned.complete)
        assertFalse(snapshot { listOf(CloudFile("loop", "Loop", true), CloudFile("loop", "Again", true)) }.complete)
        assertFalse(snapshot { parent ->
            if (parent == "root") listOf(CloudFile("season", "Season", true)) else null
        }.complete)
        assertFalse(snapshot { listOf(CloudFile("bad", "Movie.mkv", false, parentId = "wrong")) }.complete)
    }

    @Test fun nestedDirectoryRuleSurvivesStorageAndSeparatesIncompatibleGroups() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val store = MediaLibraryStore(fixture)
            val outer = LibrarySource(Folder("outer", "Outer"))
            val policy = LibraryMetadataPolicy(sourceIds = listOf(LibraryMetadataProvider.MetaTube.id))
            val inner = LibrarySource(Folder("inner", "Inner"), metadata = policy)
            val outerFile = CloudFile("outer-file", "Sea (2024) 720p.mkv", false, parentId = "outer")
            val innerFile = CloudFile("inner-file", "Sea (2024) 1080p.mkv", false, parentId = "nested")
            val group = ScreenBinding("Sea", 2024, ScreenPart(ScreenKind.Film), "shared")
            val overrides = mapOf(outerFile.id to group, innerFile.id to group)
            fun metadataByFile() = store.read("owner").works(overrides).associate { it.media.single().file.id to it.metadata }
            val expected = mapOf(outerFile.id to outer.metadata, innerFile.id to policy)
            store.edit("owner") { it.copy(sources = listOf(outer, inner)) }
            store.apply("owner", listOf(outer), mapOf("outer" to LibrarySnapshot(outer.folder, listOf(outerFile, innerFile),
                mapOf("inner" to "outer", "nested" to "inner"))))
            assertEquals(expected, metadataByFile())
            store.edit("owner") { it.copy(sources = it.sources.reversed()) }
            store.apply("owner", listOf(inner), mapOf("inner" to LibrarySnapshot(inner.folder, listOf(innerFile),
                mapOf("nested" to "inner"))))
            assertEquals(expected, metadataByFile())
        }
    }

    @Test fun siblingSeasonFoldersCombineWithoutDiscardingEpisodeVersions() {
        val first = CloudFile("s1", "Harbor (2020) S01E01.mkv", false, parentId = "season-one")
        val second = CloudFile("s2", "Harbor (2020) S02E01 1080p.mkv", false, parentId = "season-two")
        val secondAlt = second.copy(id = "s2-alt", name = "Harbor (2020) S02E01 720p.mkv")
        val source = LibrarySource(Folder("harbor", "Harbor (2020)"), files = listOf(first, second, secondAlt),
            folderParents = mapOf("season-one" to "harbor", "season-two" to "harbor"))
        val account = LibraryAccount(listOf(source))
        val series = account.works(emptyMap()).single()
        assertEquals(listOf(1, 2), series.seasons.map(LibrarySeason::number))
        assertEquals(listOf("s2", "s2-alt"), series.seasons[1].slots.single().versions.map { it.file.id })

        val conflicts = mapOf("s1" to TmdbIdentity(TmdbKind.Tv, 10), "s2" to TmdbIdentity(TmdbKind.Tv, 20))
        assertEquals(2, account.works(emptyMap(), conflicts).size)
        val withoutAncestry = LibraryAccount(listOf(source.copy(folderParents = emptyMap())))
        assertEquals(2, withoutAncestry.works(emptyMap()).size)
    }

    @Test fun confirmedSeriesIdentityMergesSeparateSourcesButRespectsManualSplitsAndPolicies() {
        val first = CloudFile("s1", "Harbor (2020) S01E01.mkv", false, parentId = "archive-a")
        val second = CloudFile("s2", "港湾 (2022) S02E01.mkv", false, parentId = "archive-b")
        val remake = CloudFile("remake", "Harbor (2024) S01E01.mkv", false, parentId = "archive-c")
        val movie = CloudFile("movie", "Harbor (2020).mp4", false, parentId = "movies")
        val sources = listOf(first, second, remake, movie).map {
            LibrarySource(Folder(checkNotNull(it.parentId), it.name), files = listOf(it))
        }
        val identity = TmdbIdentity(TmdbKind.Tv, 10)
        val links = mapOf(first.id to identity, second.id to identity, remake.id to TmdbIdentity(TmdbKind.Tv, 20),
            movie.id to TmdbIdentity(TmdbKind.Movie, 10))
        val account = LibraryAccount(sources)
        val works = account.works(emptyMap(), links)
        assertEquals(3, works.size)
        val combined = works.single { it.seasons.size == 2 }
        assertEquals(listOf(1, 2), combined.seasons.map(LibrarySeason::number))
        assertEquals(setOf(first.id, second.id), combined.media.map { it.file.id }.toSet())

        val split = ScreenBinding("港湾", 2022, ScreenPart(ScreenKind.Episode, 2, 1),
            ScreenMedia.partition(null, second.id))
        assertEquals(4, account.works(mapOf(second.id to split), links).size)
        val distinctPolicies = account.copy(sources = sources.map {
            if (it.folder.id == second.parentId) it.copy(metadata = LibraryMetadataPolicy(automatic = false)) else it
        })
        assertEquals(4, distinctPolicies.works(emptyMap(), links).size)
    }

    @Test fun explicitEpisodeRangesAndSameFolderSpecialsStayWithTheirSeries() {
        val main = CloudFile("range", "Harbor (2020) - S01E01-E02.mkv", false, parentId = "season-one")
        val special = CloudFile("special", "Harbor (2020) - S00E02.mkv", false, parentId = "extras")
        val named = special.copy(id = "named", name = "Harbor (2020) - Special - The Reunion.mkv")
        val source = LibrarySource(Folder("harbor", "Harbor (2020)"), files = listOf(main, special, named),
            folderParents = mapOf("season-one" to "harbor", "extras" to "harbor"))

        val series = LibraryAccount(listOf(source)).works(emptyMap()).single()
        assertEquals(LibraryCategory.Series, series.category)
        assertEquals(listOf(1, 0), series.seasons.map(LibrarySeason::number))
        assertEquals(ScreenPart(ScreenKind.Collection, 1, 1, 2), series.seasons.first().slots.single().part)
        assertEquals(setOf("special", "named"), series.seasons.last().slots.flatMap { slot -> slot.versions.map { it.file.id } }.toSet())
    }

    @Test fun legacyOverlapsDoNotAutomaticallySearchWhileRulesConflict() {
        val video = CloudFile("video", "Sea (2024).mkv", false, parentId = "unrecorded")
        val outer = LibrarySource(Folder("outer", "Outer"), files = listOf(video))
        val policy = LibraryMetadataPolicy(sourceIds = listOf(LibraryMetadataProvider.MetaTube.id))
        val inner = LibrarySource(Folder("inner", "Inner"), files = listOf(video), metadata = policy)
        for (sources in listOf(listOf(outer, inner), listOf(inner, outer))) {
            val work = LibraryAccount(sources).works(emptyMap()).single()
            assertEquals(policy.copy(automatic = false), work.metadata)
            assertTrue(work.metadata.searchOrder.isEmpty())
            assertFalse(work.metadata.allows(LibraryMetadataProvider.Tmdb))
        }
        val direct = video.copy(parentId = "inner")
        val directSources = listOf(outer.copy(files = listOf(direct)), inner.copy(files = listOf(direct)))
        assertEquals(policy, LibraryAccount(directSources).works(emptyMap()).single().metadata)
    }

    @Test fun providerListsMigrateAndPreserveOrderForSourcesThatAreNotInstalled() {
        val tmdb = LibraryMetadataProvider.Tmdb
        val metaTube = LibraryMetadataProvider.MetaTube
        val legacy = mapOf(
            "Default" to null,
            "TmdbOnly" to listOf(tmdb.id),
            "MetaTubeOnly" to listOf(metaTube.id),
            "TmdbFirst" to listOf(tmdb.id, metaTube.id),
            "MetaTubeFirst" to listOf(metaTube.id, tmdb.id),
        )
        for ((order, expected) in legacy) {
            val migrated = LibraryMetadataPolicy.from(JSONObject().put("order", order).put("automatic", false))
            assertFalse(migrated.automatic)
            assertEquals(expected, migrated.sourceIds)
            assertEquals(migrated, LibraryMetadataPolicy.from(migrated.json()))
        }
        val plan = LibraryMetadataPolicy(sourceIds = listOf(metaTube.id, "custom:catalog", tmdb.id))
        assertEquals(plan, LibraryMetadataPolicy.from(plan.json()))
        assertEquals(listOf(metaTube, tmdb), plan.searchOrder)
        assertTrue(plan.priority(metaTube) < plan.priority(tmdb))

        val empty = LibraryMetadataPolicy(sourceIds = emptyList())
        assertEquals(empty, LibraryMetadataPolicy.from(empty.json()))
        assertFalse(empty.allows(tmdb))
        assertFalse(empty.allows(metaTube))
        assertTrue(empty.searchOrder.isEmpty())
    }

    @Test fun nsfwClassificationSurvivesDisconnectAndFilteringWithoutLeakingCachedDetails() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val store = MetaTubeMatchStore(fixture)
            val endpoint = android.net.Uri.parse("https://metadata.example")
            val match = MetaTubeMatch(MetaTubeCandidate("source", "movie", "SSIS-448", "Example metadata title"),
                "", "", null, "", listOf("Example actor"), listOf("Example genre"))
            fun file(id: String, name: String = "Local title (2024).mkv") =
                CloudFile(id, name, false, parentId = "outer")
            val bound = file("bound")
            val version = file("version")
            val codeOnly = file("code", "SSIS-448.mkv")
            val stale = file("stale", "SSIS-449.mkv")
            val dedicated = file("dedicated")
            val removed = file("removed")
            store.bind("owner", bound.id, endpoint, match)
            store.bind("owner", stale.id, endpoint, match.copy(automatic = true))
            store.unbind("owner", listOf(removed.id), endpoint)
            val files = listOf(bound, version, codeOnly, stale, dedicated, removed)
            val bindings = store.nsfwBindings("owner", files.asSequence().map(CloudFile::id))
            assertEquals(setOf(bound.id, stale.id), bindings.keys)
            assertTrue(store.nsfwBindings("other-owner", files.asSequence().map(CloudFile::id)).isEmpty())

            fun work(vararg items: CloudFile, metadata: LibraryMetadataPolicy = LibraryMetadataPolicy()) =
                LibraryWork("Local title", 2024, LibraryCategory.Films,
                    items.map { ScreenMedia(it, parseScreenTitle(it.name), null) }, metadata)
            val matched = work(bound, version)
            val dedicatedWork = work(dedicated, metadata = LibraryMetadataPolicy(sourceIds = listOf(LibraryMetadataProvider.MetaTube.id)))
            val generic = listOf(work(codeOnly), work(stale), work(removed))
            val presentation = LibraryPresentation("owner", emptyList(), listOf(matched, dedicatedWork) + generic,
                mapOf(version.id to MediaAnnotation(MediaLabel.Blue)), emptyMap(), incomplete = false, nsfwBindings = bindings)
            assertEquals(LibraryCategory.Nsfw, presentation.categoryOf(matched))
            assertEquals(LibraryCategory.Unclassified, presentation.categoryOf(dedicatedWork))
            assertTrue(presentation.isNsfw(dedicatedWork))
            assertEquals(listOf(dedicatedWork) + generic, presentation.collectionWorks(LibraryCategory.Unclassified, null))
            assertTrue(presentation.collectionWorks(LibraryCategory.Films, null).isEmpty())
            assertEquals(5, presentation.collectionWorks(LibraryCategory.All, null).size)
            val filtered = presentation.collectionWorks(LibraryCategory.Nsfw, MediaLabel.Blue).single()
            assertEquals(version.id, filtered.media.single().file.id)
            assertTrue(presentation.isNsfw(filtered))
            assertEquals("Local title", presentation.displayTitle(filtered))
            assertNull(presentation.metaTubeBinding(filtered))
            assertTrue(LibraryNsfwFilter(actor = "example actor", tag = "Example genre").matches(match))
            assertFalse(LibraryNsfwFilter(tag = "Unknown genre").matches(match))
        }
    }

    @Test fun libraryShelvesUseConfirmedProviderAndNotFileNameInference() {
        fun work(id: String, name: String, category: LibraryCategory) = LibraryWork(name, null, category,
            listOf(ScreenMedia(CloudFile(id, "$name.mkv", false), parseScreenTitle(name), null)))
        val inferredMovie = work("movie", "Local film (2024)", LibraryCategory.Films)
        val inferredSeries = work("series", "Local series S01E01", LibraryCategory.Series)
        val linkedMovie = work("linked-film", "Known", LibraryCategory.Unclassified)
        val linkedSeries = work("linked-tv", "Known series", LibraryCategory.Unclassified)
        val data = LibraryPresentation("owner", emptyList(), listOf(inferredMovie, inferredSeries, linkedMovie, linkedSeries),
            emptyMap(), emptyMap(), incomplete = false, tmdbLinks = mapOf(
                "linked-film" to TmdbIdentity(TmdbKind.Movie, 1), "linked-tv" to TmdbIdentity(TmdbKind.Tv, 2)))
        assertEquals(listOf(inferredMovie, inferredSeries), data.collectionWorks(LibraryCategory.Unclassified, null))
        assertEquals(listOf(linkedMovie), data.collectionWorks(LibraryCategory.Films, null))
        assertEquals(listOf(linkedSeries), data.collectionWorks(LibraryCategory.Series, null))
    }

    @Test fun metadataCacheClearKeepsMetaTubeLinksAndRejectsPreClearResults() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val store = MetaTubeMatchStore(fixture)
            val endpoint = android.net.Uri.parse("https://metadata.example")
            val match = MetaTubeMatch(MetaTubeCandidate("source", "movie", "MOV-123", "Example title"),
                "Old summary", "", null, "", listOf("Example actor"), listOf("Example genre"))
            val epoch = MetaTubeConfigStore.revision.value
            assertTrue(store.bind("owner", "manual", endpoint, match, epoch))
            assertTrue(store.bindAutomatic("owner", listOf("automatic"), endpoint, match, epoch))
            assertTrue(store.unbind("owner", listOf("removed"), endpoint, epoch))
            assertTrue(store.bind("other", "manual", endpoint, match, epoch))
            store.clearCache("owner")

            val cleared = checkNotNull(store.read("owner", listOf("manual"), endpoint))
            assertEquals(match.movie, cleared.movie)
            assertEquals("", cleared.summary)
            assertTrue(cleared.cast.isEmpty())
            assertTrue(cleared.needsDetails)
            assertFalse(cleared.automatic)
            assertEquals(match, store.read("other", listOf("manual"), endpoint))
            assertFalse(store.allowsAutomatic("owner", listOf("removed"), endpoint, match.movie.number))
            assertFalse(store.bind("owner", "manual", endpoint, match, epoch))
            assertFalse(store.refresh("owner", listOf("manual"), endpoint, cleared, match, epoch))
            val next = MetaTubeConfigStore.revision.value
            assertTrue(store.refresh("owner", listOf("manual"), endpoint, cleared, match, next))
            assertEquals(match, store.read("owner", listOf("manual"), endpoint))
            val automatic = checkNotNull(store.read("owner", listOf("automatic"), endpoint))
            assertTrue(store.refresh("owner", listOf("automatic"), endpoint, automatic, match, next))
            assertTrue(store.read("owner", listOf("automatic"), endpoint)?.automatic == true)
        }
    }

    @Test fun thePornDbRespectsFolderPriorityAndRetainsNsfwClassificationAfterCleanup() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val file = CloudFile("file", "MOCK-123.mkv", false, parentId = "folder")
            val meta = LibraryMetadataProvider.MetaTube
            val tpdb = LibraryMetadataProvider.ThePornDb
            val tmdb = LibraryMetadataProvider.Tmdb
            val order = LibraryMetadataPolicy(sourceIds = listOf(tpdb.id, meta.id, tmdb.id))
            assertEquals(listOf(tpdb, meta, tmdb), LibraryMetadataPolicy.from(order.json()).searchOrder)
            val work = LibraryWork("Local title", null, LibraryCategory.Films,
                listOf(ScreenMedia(file, parseScreenTitle(file.name), null)), order)
            val match = ThePornDbMatch("tpdb-fixture", "MOCK-123", "ThePornDB title", "Summary", "2024-04-12",
                120, "Studio", listOf("Actor"), listOf("Tag"), "https://cdn.theporndb.net/covers/example.jpg")
            val metaMatch = MetaTubeMatch(MetaTubeCandidate("catalog", "fixture", "MOCK-123", "MetaTube title"),
                "", "", null, "", emptyList(), emptyList(), automatic = true)
            val identity = TmdbIdentity(TmdbKind.Movie, 1)
            val store = ThePornDbMatchStore(fixture)
            val revision = ThePornDbConfigStore.revision.value
            assertTrue(store.bind("owner", file.id, match, revision))
            val saved = store.read("owner", sequenceOf(file.id), includeMetadata = true)
            val view = LibraryPresentation("owner", emptyList(), listOf(work), emptyMap(), emptyMap(), incomplete = false,
                tmdbLinks = mapOf(file.id to identity), metaTube = mapOf(file.id to metaMatch),
                thePornDb = saved.matches, thePornDbNsfwBindings = saved.nsfwBindings)
            assertEquals(match, view.adultMetadata(work))
            assertEquals(match.title, view.displayTitle(work))
            assertEquals(match.posterUrl, view.thePornDbPoster(work)?.url)
            assertTrue(LibraryNsfwFilter(actor = "Actor", tag = "Tag").matches(view.nsfwMetadata(work)))
            assertNull(view.tmdbIdentity(work))
            assertEquals(LibraryCategory.Nsfw, view.categoryOf(work))
            val manualTmdb = view.copy(tmdbManualFiles = setOf(file.id))
            assertEquals(identity, manualTmdb.tmdbIdentity(work))
            assertEquals(LibraryCategory.Films, manualTmdb.categoryOf(work))
            assertNull(manualTmdb.nsfwMetadata(work))
            val reordered = work.copy(metadata = LibraryMetadataPolicy(sourceIds = listOf(meta.id, tpdb.id)))
            assertEquals(metaMatch, view.metaTubeMatch(reordered))
            val removed = work.copy(metadata = LibraryMetadataPolicy(sourceIds = listOf(tmdb.id)))
            assertEquals(identity, view.tmdbIdentity(removed))
            assertEquals(LibraryCategory.Unclassified, view.copy(works = listOf(removed), tmdbLinks = emptyMap()).categoryOf(removed))
            assertTrue(store.read("other-owner", sequenceOf(file.id), true).matches.isEmpty())
            assertTrue(store.read("owner", sequenceOf(file.id), false).matches.isEmpty())
            store.clearCache("owner")
            assertFalse(store.bind("owner", file.id, match, revision))
            val cleared = store.read("owner", sequenceOf(file.id), true)
            assertTrue(cleared.matches.isEmpty())
            val afterCleanup = view.copy(thePornDb = cleared.matches, thePornDbNsfwBindings = cleared.nsfwBindings,
                metaTube = emptyMap())
            assertTrue(afterCleanup.isNsfw(work))
            assertNull(afterCleanup.thePornDbPoster(work))
            assertEquals(LibraryCategory.Nsfw, afterCleanup.copy(tmdbLinks = emptyMap()).categoryOf(work))
        }
    }

    @Test fun nsfwBrowseGroupsStayIndependentOfTheSortAndIncludeEveryActorAndTag() {
        val latest = CloudFile("new-version", "Alpha.mkv", false, created = "2024-03-03T06:00:00+08:00")
        val older = CloudFile("old-version", "Alpha.mkv", false, created = "2023-12-01T00:00:00Z")
        val other = CloudFile("other", "Zulu.mkv", false, created = "2024-03-02T00:00:00Z")
        val unmatched = CloudFile("unmatched", "No tags.mkv", false)
        val policy = LibraryMetadataPolicy(sourceIds = listOf(LibraryMetadataProvider.MetaTube.id))
        fun work(title: String, vararg versions: CloudFile) = LibraryWork(title, null, LibraryCategory.Unclassified,
            versions.map { ScreenMedia(it, parseScreenTitle(it.name), null) }, policy)
        fun match(id: String, title: String, release: String, cast: List<String>, genres: List<String>) =
            MetaTubeMatch(MetaTubeCandidate("provider", id, "MOV-123", title), "", release, null, "", cast, genres)
        val alpha = work("Alpha", latest, older)
        val zulu = work("Zulu", other)
        val unknown = work("No tags", unmatched)
        val works = listOf(zulu, unknown, alpha)
        val data = LibraryPresentation("owner", emptyList(), works, emptyMap(), emptyMap(), incomplete = false,
            metaTube = mapOf(
                latest.id to match("a", alpha.title, "2023-04-13", listOf("Riley", "Avery"), listOf("4K", "Drama", "4k")),
                other.id to match("b", zulu.title, "2021-08-02", listOf("Riley"), listOf("Drama")),
            ))
        val byTitle = LibraryBrowsePresentation(LibraryBrowseGrouping.Actor, LibraryBrowseSort.Title, descending = false)
        val actor = data.browseSections(works, byTitle)
        val descending = data.browseSections(works, byTitle.copy(descending = true))
        assertEquals(listOf("actor:value:avery", "actor:value:riley", "actor:missing"), actor.map { it.key })
        assertEquals(actor.map { it.key }, descending.map { it.key })
        assertEquals(listOf(listOf(alpha), listOf(alpha, zulu), listOf(unknown)), actor.map { it.works })
        assertEquals(listOf(zulu, alpha), descending[1].works)

        val tag = data.browseSections(works, byTitle.copy(grouping = LibraryBrowseGrouping.Tag))
        assertEquals(listOf("tag:value:4k", "tag:value:drama", "tag:missing"), tag.map { it.key })
        assertEquals(listOf(listOf(alpha), listOf(alpha, zulu), listOf(unknown)), tag.map { it.works })
        val release = data.browseSections(works, byTitle.copy(grouping = LibraryBrowseGrouping.Released))
        assertEquals(listOf("2023", "2021"), release.take(2).map { it.label })
        assertEquals(listOf(listOf(alpha), listOf(zulu), listOf(unknown)), release.map { it.works })

        val added = data.browseSections(works, byTitle.copy(grouping = LibraryBrowseGrouping.Added))
        assertEquals(listOf(listOf(alpha, zulu), listOf(unknown)), added.map { it.works })
        val byNewest = byTitle.copy(grouping = LibraryBrowseGrouping.None, sort = LibraryBrowseSort.Added, descending = true)
        assertEquals(listOf(alpha, zulu, unknown), data.browseSections(works, byNewest).single().works)

        WorkspaceFixtureApplication(context).use { fixture ->
            val prefs = fixture.getSharedPreferences("nsfw-organization", android.content.Context.MODE_PRIVATE)
            assertEquals(LibraryBrowsePresentation(), LibraryBrowsePresentation.load(prefs))
            byTitle.save(prefs)
            assertEquals(byTitle, LibraryBrowsePresentation.load(prefs))
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun optedInTrackingRegistersAndCancelsThePeriodicSystemJob() {
        assumeTrue(context.packageName.endsWith(".qa"))
        val scheduler = context.getSystemService(JobScheduler::class.java)
        fun jobs() = scheduler.allPendingJobs.filter { it.service.className == LibraryFollowJob::class.java.name }
        assumeTrue(jobs().isEmpty())
        try {
            LibraryFollowJob.schedule(context, "isolated-scheduler-fixture")
            val job = jobs().single()
            assertTrue(job.isPeriodic)
            assertEquals(60 * 60 * 1000L, job.intervalMillis)
            assertTrue(job.requiredNetwork != null)
            assertNotEquals("isolated-scheduler-fixture", job.extras.getString("owner"))
            LibraryFollowJob.schedule(context, null)
            assertTrue(jobs().isEmpty())
        } finally {
            LibraryFollowJob.schedule(context, null)
        }
    }

    @Test fun aNewProcessReadsLocalLabelsAndNotesByTheOwningFileIdentity() {
        val arguments = InstrumentationRegistry.getArguments()
        val phase = arguments.getString("libraryPhase")
        val run = arguments.getString("libraryRun")
        assumeTrue(phase in listOf("seed", "reopen") && run?.matches(Regex("[a-zA-Z0-9-]+")) == true)
        val fixture = WorkspaceFixtureApplication(context, File(context.cacheDir, "library-restart-$run"))
        val store = MediaLibraryStore(fixture)
        val pid = File(fixture.filesDir, "pid")
        val local = MediaAnnotation(MediaLabel.Blue, "Synthetic note")
        val file = CloudFile("stable", "Sea S01E01.mkv", false, parentId = "old")
        val source = LibrarySource(Folder("library", "Synthetic folder"),
            files = listOf(file))
        if (phase == "seed") {
            store.edit("owner-a") { it.copy(sources = listOf(source), annotations = mapOf(file.id to local)) }
            store.edit("owner-b") { it.copy(annotations = mapOf(file.id to MediaAnnotation(MediaLabel.Orange, "Other"))) }
            pid.writeText(Process.myPid().toString())
        } else fixture.use {
            assertNotEquals(pid.readText(), Process.myPid().toString())
            val old = store.read("owner-a")
            assertEquals(listOf(file.id), old.works(emptyMap()).flatMap { it.media }.map { it.file.id })
            val moved = old.sources.single().files.orEmpty().single().copy(parentId = "new", name = "Moved.mkv")
            store.edit("owner-a") { account -> account.copy(sources = listOf(source.copy(files = listOf(moved)))) }
            assertEquals(local, store.read("owner-a").annotations[moved.id])
            assertEquals(MediaLabel.Orange, store.read("owner-b").annotations[moved.id]?.label)
            store.clear("owner-a")
            assertTrue(store.read("owner-a").annotations.isEmpty())
            assertEquals("Other", store.read("owner-b").annotations[moved.id]?.note)
        }
    }

    @Test fun legacySourceSnapshotsMigrateAndShareIdenticalFileRecords() {
        WorkspaceFixtureApplication(context).use { fixture ->
            val owner = "compact-library"
            val movie = CloudFile("movie", "Example (2024).mkv", false,
                fileSize = 1264u, parentId = "nested", created = "2024-02-03T00:00:00Z")
            val file = File(fixture.noBackupFilesDir, "media-library/${digestKey("media-library", owner)}.json")
            val rows = JSONArray(listOf("root", "nested").map { id ->
                JSONObject().put("id", id).put("name", id).put("revision", id)
                    .put("follow", true).put("baseline", true).put("files", JSONArray().put(movie.listingJson()))
            })
            writeAtomic(file, JSONObject().put("version", 1).put("owner", owner)
                .put("sources", rows).put("annotations", JSONObject()).put("seen", JSONArray()))
            val oldSize = file.length()
            val store = MediaLibraryStore(fixture)
            val legacy = store.read(owner)
            assertEquals(listOf("movie", "movie"), legacy.sources.flatMap { it.files.orEmpty() }.map(CloudFile::id))
            assertEquals(legacy, store.edit(owner) { it })
            val compact = JSONObject(file.readText())
            assertEquals(2, compact.getInt("version"))
            assertEquals(1, compact.getJSONArray("videos").length())
            assertEquals(legacy, store.read(owner))
            assertTrue(file.length() < oldSize)

            val settings = LibraryMetadataPolicy(sourceIds = listOf(LibraryMetadataProvider.MetaTube.id))
            val beforeClear = store.edit(owner) { previous ->
                previous.copy(sources = previous.sources.map {
                    it.copy(metadata = settings, excludedFolderIds = setOf("excluded"), folderParents = mapOf("nested" to "root"))
                }, annotations = mapOf(movie.id to MediaAnnotation(MediaLabel.Blue, "Saved note")), seen = setOf(movie.id))
            }
            val cleared = store.clearSnapshots(owner)
            assertEquals(beforeClear.annotations, cleared.annotations)
            assertEquals(beforeClear.seen, cleared.seen)
            for ((old, current) in beforeClear.sources.zip(cleared.sources)) {
                assertNotEquals(old.revision, current.revision)
                assertEquals(old.copy(files = null, folderParents = emptyMap(), revision = current.revision), current)
            }
            assertEquals(cleared, store.clearSnapshots(owner))
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun drawerLibraryRendersPosterShelvesAndKeepsCachedVersionsDuringAnInterruptedScan() {
        WorkspaceFixtureApplication(context).use { fixture ->
            fixture.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            val unsupportedRequests = ConcurrentLinkedQueue<String>()
            val history = TransferHistory(fixture).apply { activate("fixture-library") }
            val owner = checkNotNull(history.verifiedAccountScope())
            val catalog = MediaLibraryStore(fixture)
            val source = Folder("chosen", "Synthetic collection")
            val listings = DriveListingCache(fixture)
            fun cache(parent: String, rows: List<CloudFile>?) =
                assertTrue(listings.write(owner, parent, rows, listings.beginRead()))
            cache(source.id, listOf(CloudFile("nested", "Season", folder = true),
                CloudFile("film", "North Shore (2024).mkv", folder = false)))
            val episodes = listOf(CloudFile("one", "Bay S01E02 1080p.mkv", folder = false),
                CloudFile("two", "Bay S01E02 720p.mkv", folder = false))
            cache("nested", episodes)
            catalog.edit(owner) { it.copy(sources = listOf(LibrarySource(source))) }
            val gateway = object : Gateway {
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                    "init" -> true
                    "info" -> entry("chosen", source.name, "Folder")
                    "account" -> JSONObject()
                    "starred" -> JSONArray()
                    "files" -> if (args.toMap()["parent"] == "") JSONArray().put(entry("chosen", source.name, "Folder"))
                        else {
                            unsupportedRequests.add("files:${args.toMap()["parent"]}")
                            error("The library must use the shared directory cache")
                        }
                    else -> {
                        unsupportedRequests.add(operation)
                        error("Unexpected fixture operation $operation")
                    }
                }
            }
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
                val model = screen.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(fixture, gateway, CloudPreviews { null }, history) }
                    })["library-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                }
                wait(screen, "signed-in file list") { model.entries.any { file -> file.id == "chosen" } && !model.loading }
                screen.onActivity { it.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).setDrawerOpen(true, animate = false) }
                val title = context.getString(R.string.library_title)
                revealDrawerItem(screen, title)
                screen.onActivity { check(checkNotNull(it.fixtureDrawer().fixtureItem(title)).performClick()) }
                wait(screen, "two poster cards") {
                    model.page == Page.Library && !model.loading && row(it, "Bay") != null && row(it, "North Shore") != null
                }
                wait(screen, "scrolling bottom space with the large library title") { activity ->
                    val toolbar = activity.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout)
                    val home = activity.findViewById<RecyclerView>(R.id.workspace_list)
                    val overlay = activity.findViewById<View>(R.id.workspace_library_cache_overlay)
                    val button = activity.findViewById<View>(R.id.library_cache_details_bar)
                    toolbar.isExpanded && !overlay.isShown && overlay.parent is CoordinatorLayout &&
                        !home.clipToPadding && home.paddingBottom > button.minimumHeight
                }
                screen.onActivity { activity ->
                    val home = activity.findViewById<RecyclerView>(R.id.workspace_list)
                    assertEquals(RecyclerView.VERTICAL, (home.layoutManager as LinearLayoutManager).orientation)
                    for (title in listOf("Bay", "North Shore")) {
                        val poster = checkNotNull(row(activity, title))
                        val shelf = generateSequence(poster) { it.parent as? View }.filterIsInstance<RecyclerView>().first()
                        assertEquals(RecyclerView.HORIZONTAL, (shelf.layoutManager as LinearLayoutManager).orientation)
                    }
                }
                val blue = context.getString(R.string.library_blue)
                awaitFixtureActivity(LibraryDetailActivity::class.java) {
                    screen.onActivity { assertTrue(checkNotNull(row(it, "Bay")).performClick()) }
                }.use { detail ->
                    val episode = context.getString(R.string.screen_season_value, 1) + " · " +
                        context.getString(R.string.screen_episode_value, 2)
                    val versionsButton = context.getString(R.string.ui_item_actions, episode)
                    wait(detail, "work details opened") { model.location.libraryFileId != null }
                    detail.onActivity {
                        val details = it.findViewById<RecyclerView>(R.id.workspace_list)
                        if (details.allViews.none { view -> view.contentDescription == versionsButton && view.isShown }) {
                            details.scrollToPosition(1)
                        }
                    }
                    wait(detail, "episode versions on the work page") { activity ->
                        activity.findViewById<RecyclerView>(R.id.workspace_list).allViews.any { it.contentDescription == versionsButton }
                    }
                    detail.onActivity { activity ->
                        check(activity.findViewById<RecyclerView>(R.id.workspace_list).allViews
                            .first { it.contentDescription == versionsButton }.performClick())
                    }
                    wait(detail, "two versions of the same episode") {
                        choices(it).map(Choice::title).toSet() == setOf("Bay S01E02 1080p.mkv", "Bay S01E02 720p.mkv")
                    }
                    tap(detail, "Bay S01E02 720p.mkv")
                    tap(detail, context.getString(R.string.library_annotation))
                    wait(detail, "local note editor") { control(context.getString(R.string.library_no_label)) != null }
                    detail.onActivity { check(checkNotNull(control(context.getString(R.string.library_no_label))).performClick()) }
                    tapMenuItem(detail, blue)
                    wait(detail, "saved color selection") { control(context.getString(R.string.library_blue)) != null }
                    detail.onActivity { check(checkNotNull(control(context.getString(R.string.ui_save))).performClick()) }
                    wait(detail, "saved note reflected in poster state") { model.library?.annotations?.get("two")?.label == MediaLabel.Blue }
                    detail.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                }
                wait(screen, "back on the poster wall") { model.location.libraryFileId == null && row(it, "Bay") != null }
                toolbar(screen, R.string.library_filter)
                tap(screen, context.getString(R.string.library_color))
                tap(screen, blue)
                wait(screen, "label filter") { row(it, "Bay") != null && row(it, "North Shore") == null }
                toolbar(screen, R.string.library_filter)
                tap(screen, context.getString(R.string.library_color))
                tap(screen, context.getString(R.string.library_any_label))
                fun changeSeasonExclusion() {
                    toolbar(screen, R.string.library_sources)
                    tap(screen, source.name)
                    tap(screen, context.getString(R.string.library_excluded_folders))
                    val checkbox = context.getString(R.string.library_exclusions_check, "Season")
                    val save = context.getString(R.string.ui_save)
                    fun seasonCheck() = WindowInspector.getGlobalWindowViews().asSequence()
                        .flatMap { it.allViews }.firstOrNull { it.isShown && it.contentDescription?.toString() == checkbox }
                    wait(screen, "cached Season folder checkbox") { seasonCheck() != null }
                    screen.onActivity { assertTrue(checkNotNull(seasonCheck()).performClick()) }
                    screen.onActivity { assertTrue(checkNotNull(control(save)).performClick()) }
                }
                changeSeasonExclusion()
                wait(screen, "excluded child removed from library") {
                    row(it, "Bay") == null && row(it, "North Shore") != null &&
                        catalog.read(owner).sources.single().excludedFolderIds == setOf("nested")
                }
                changeSeasonExclusion()
                wait(screen, "reincluded child restored from cache") {
                    row(it, "Bay") != null && catalog.read(owner).sources.single().excludedFolderIds.isEmpty()
                }
                toolbar(screen, R.string.library_sources)
                tap(screen, source.name)
                tap(screen, context.getString(R.string.library_follow))
                wait(screen, "first complete follow baseline") { model.library?.sources?.singleOrNull()?.baseline == true }
                cache("nested", null)
                screen.onActivity { model.refreshFromUi() }
                wait(screen, "failed scan keeps the last complete snapshot") {
                    model.library?.incomplete == true && row(it, "Bay") != null && row(it, "North Shore") != null
                }
                toolbar(screen, R.string.library_sources)
                tap(screen, source.name)
                tap(screen, context.getString(R.string.library_unfollow))
                wait(screen, "disposed follow baseline") { !catalog.read(owner).sources.single().follow }
                toolbar(screen, R.string.library_sources)
                tap(screen, source.name)
                tap(screen, context.getString(R.string.library_remove))
                val confirmation = context.getString(R.string.library_remove_source_action)
                val cancel = context.getString(R.string.ui_cancel)
                wait(screen, "removal confirmation") { control(confirmation) != null && control(cancel) != null }
                screen.onActivity { assertTrue(checkNotNull(control(cancel)).performClick()) }
                assertEquals(source.id, catalog.read(owner).sources.single().folder.id)
                toolbar(screen, R.string.library_sources)
                tap(screen, source.name)
                tap(screen, context.getString(R.string.library_remove))
                wait(screen, "removal confirmation") { control(confirmation) != null }
                screen.onActivity { assertTrue(checkNotNull(control(confirmation)).performClick()) }
                wait(screen, "confirmed source removal") { catalog.read(owner).sources.isEmpty() }
                assertTrue("Unexpected fixture calls: $unsupportedRequests", unsupportedRequests.isEmpty())
            }
        }
    }

    private fun entry(id: String, title: String, kind: String = "File") =
        JSONObject().put("id", id).put("name", title).put("kind", kind)

    private fun row(activity: MainActivity, name: String): View? =
        activity.findViewById<RecyclerView>(R.id.workspace_list).allViews.filterIsInstance<TextView>()
            .firstOrNull { it.text.toString() == name && it.isShown }
            ?.let { label -> generateSequence<View>(label) { it.parent as? View }.firstOrNull(View::isClickable) }

    private fun toolbar(screen: FixtureActivity<MainActivity>, label: Int) {
        val name = context.getString(label)
        val visible = screen.onActivity { activity ->
            val menu = activity.findViewById<NavDrawerLayout>(R.id.workspace_toolbar_layout).toolbar
            val button = menu.allViews.firstOrNull { it.isShown && it.isClickable && it.contentDescription == name }
            if (button != null) {
                assertTrue(button.performClick())
                true
            } else {
                assertTrue(menu.showOverflowMenu())
                false
            }
        }
        if (!visible) tapMenuItem(screen, name)
    }

    private fun <A : AppCompatActivity> tapMenuItem(screen: FixtureActivity<A>, name: String) {
        wait(screen, "menu action $name") { menuList(name) != null }
        screen.onActivity {
            val list = checkNotNull(menuList(name))
            val index = (0 until list.count).first { (list.getItemAtPosition(it) as? android.view.MenuItem)?.title == name }
            val row = list.getChildAt(index - list.firstVisiblePosition)
            assertTrue(list.performItemClick(row, index, list.adapter.getItemId(index)))
        }
    }

    private fun menuList(name: String): ListView? = WindowInspector.getGlobalWindowViews().asSequence()
        .flatMap { it.allViews }.filterIsInstance<ListView>().firstOrNull { list ->
            list.childCount > 0 && (0 until list.count).any {
                (list.getItemAtPosition(it) as? android.view.MenuItem)?.title == name
            }
        }

    private fun control(name: String): View? = WindowInspector.getGlobalWindowViews().asSequence()
        .flatMap { it.allViews }.filterIsInstance<TextView>().firstOrNull { it.text.toString() == name && it.isShown }
        ?.let { label -> generateSequence<View>(label) { it.parent as? View }.firstOrNull(View::isClickable) }

    private fun choices(activity: AppCompatActivity): List<Choice> =
        (activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet)?.actions.orEmpty()

    private fun <A : AppCompatActivity> tap(screen: FixtureActivity<A>, title: String) {
        wait(screen, title) {
            val sheet = it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
            val list = sheet?.view?.findViewById<ListView>(R.id.cloud_sheet_actions)
            list != null && list.childCount > 0 && sheet.actions.any { choice -> choice.title == title }
        }
        screen.onActivity {
            val sheet = it.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as CloudActionSheet
            val list = checkNotNull(sheet.view).findViewById<ListView>(R.id.cloud_sheet_actions)
            val index = sheet.actions.indexOfFirst { choice -> choice.title == title }
            assertTrue(list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, list.adapter.getItemId(index)))
        }
    }

    private fun <A : AppCompatActivity> wait(screen: FixtureActivity<A>, label: String, condition: (A) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 9_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (screen.onActivity(condition)) return
            SystemClock.sleep(50)
        }
        assertTrue(label, screen.onActivity(condition))
    }
}
