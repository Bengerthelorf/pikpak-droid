package com.snaix.pikpak

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in only. Uses the signed-in Test profile and its committed local tree. */
class LiveLibraryIndexTest {
    @Test fun compareNativeWithLocalWalk() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveLibrary") == "yes")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DroidApplication
        require(app.packageName.endsWith(".qa"))
        val api = CloudApi(app,app.accounts)
        val session = checkNotNull(app.accounts.restore(TransferHistory(app),api::sessionCall))
        val owner = session.account.dataScope
        val cache = DriveListingCache(app)
        val store = MediaLibraryStore(app)
        val catalog = TmdbCatalog(app)
        val grouping = LibraryDatabase.get(app).grouping
        val bindings = ScreenBindings(app)
        val language = tmdbMetadataLanguage(app)
        val timings = List(11) {
            val start = SystemClock.elapsedRealtimeNanos()
            val account = store.read(owner)
            val matches = catalog.library(owner, language)
            grouping.resolve(owner, account, bindings.read(owner), matches.links)
            (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
        }
        Log.i("LibraryTiming", "local read and grouping ms=$timings")
        val sources = store.read(owner).sources
        check(sources.isNotEmpty() && api.supportsMediaIndex)
        cache.compactLegacy(owner,api)
        var indexed = 0
        var videos = 0
        var fullMs = 0L
        var warmMs = 0L
        var walkMs = 0L
        for (source in sources) {
            val start = SystemClock.elapsedRealtime()
            val result = api.nativeLibraryTree(owner,source.copy(indexRevision=null),cache)
            fullMs += SystemClock.elapsedRealtime()-start
            if (result == null) continue
            val snapshot = result.snapshot
            val warmStart = SystemClock.elapsedRealtime()
            val warm = api.nativeLibraryTree(owner,source.copy(files=snapshot.files,folderParents=snapshot.folderParents,
                otherParents=snapshot.otherParents,indexRevision=snapshot.indexRevision),cache)
            warmMs += SystemClock.elapsedRealtime()-warmStart
            assertTrue(warm == result)
            val walkStart = SystemClock.elapsedRealtime()
            val walk = scanLibraryFileTree(source.folder,source.excludedFolderIds,readCached = {
                cache.readAfterIndex(owner,it) ?: api.cachedDriveListing(it)
            })
            walkMs += SystemClock.elapsedRealtime()-walkStart
            assertTrue(walk.complete && walk.files == result.files)
            assertTrue(walk.snapshot.folderParents == snapshot.folderParents)
            assertTrue(walk.snapshot.files.associateBy(CloudFile::id) == snapshot.files.associateBy(CloudFile::id))
            indexed++
            videos += snapshot.files.size
        }
        Log.i("LibraryTiming","native=$indexed/${sources.size} videos=$videos fullMs=$fullMs warmMs=$warmMs walkMs=$walkMs")
        assertEquals("Some sources fell back to local traversal", sources.size, indexed)
    }
}
