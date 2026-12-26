package com.snaix.pikpak.workspace

import android.app.Application
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.snaix.pikpak.*
import com.snaix.pikpak.about.DriveActivity
import com.snaix.pikpak.sync.AccountDataSync
import com.snaix.pikpak.about.DriveActivityReader
import com.snaix.pikpak.account.*
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.*
import com.snaix.pikpak.drive.preview.*
import com.snaix.pikpak.library.*
import com.snaix.pikpak.library.cache.*
import com.snaix.pikpak.library.metadata.*
import com.snaix.pikpak.library.metatube.*
import com.snaix.pikpak.library.theporndb.ThePornDbConfigStore
import com.snaix.pikpak.library.theporndb.ThePornDbMatchStore
import com.snaix.pikpak.library.tmdb.*
import com.snaix.pikpak.library.ui.LibraryEpisodeShelf
import com.snaix.pikpak.library.ui.LibraryHomePage
import com.snaix.pikpak.library.ui.libraryClipSource
import com.snaix.pikpak.player.*
import com.snaix.pikpak.player.danmaku.forgetDanmakuSeasons
import com.snaix.pikpak.settings.*
import com.snaix.pikpak.share.*
import com.snaix.pikpak.transfer.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// A cancelled scan may still be unwinding a network request. Keep that worker slot occupied.
private val sharedFolderStatsDispatcher = Dispatchers.IO.limitedParallelism(1)
private val libraryClipLookup = kotlinx.coroutines.sync.Mutex()
private const val INDEX_CHECK_INTERVAL_MS = 60_000L

/** Only the library home checks the remote tree. Category/actor navigation reuses its snapshot. */
internal fun shouldCheckLibraryIndex(
    home: Boolean, hasRoots: Boolean, supported: Boolean, automatic: Boolean, manual: Boolean,
    now: Long, success: Long?, failure: Long?,
): Boolean {
    if (!home || !hasRoots || !supported) return false
    if (manual) return true
    return automatic && (success == null || now - success >= INDEX_CHECK_INTERVAL_MS) &&
        (failure == null || now - failure >= INDEX_CHECK_INTERVAL_MS)
}
private const val MAX_SCOPED_STATS = 512
private const val DRAWER_REFRESH_INTERVAL_MS = 120_000L

internal class CloudModel(application: DroidApplication) : AndroidViewModel(application) {
    private val accounts = application.accounts
    private val api = CloudApi(application, accounts)
    internal val accountDataSync = AccountDataSync(application, accounts, api, ::personalDataImported)
    private val transferHistory = TransferHistory(application)
    private val playbackDisk get() = getApplication<DroidApplication>().playbackDisk
    internal val tmdbClient by lazy { TmdbClient() }

    fun accountSession(): AccountSession? = accounts.current.value
    fun isCurrentAccount(stamp: AccountSession?) = accounts.isCurrent(stamp)

    fun personalDataForeground() {
        accountDataSync.foreground()
        if (!starting && !renewingSession) loadDrawerAccount()
    }

    suspend fun syncPersonalData() {
        val session = checkNotNull(accountSession()) { appString(R.string.watch_requires_signin) }
        accountDataSync.personal(session)
    }

    private suspend fun personalDataImported(session: AccountSession, sections: Set<String>) {
        val access = playbackAccess()?.takeIf { it.stamp == session } ?: return
        if ("settings/schedule" in sections) {
            com.snaix.pikpak.ScheduledBackupJob.schedule(getApplication(), session.account.dataScope)
        }
        if ("drive/folder-covers" in sections) coverRevision++
        val roots = "media-library/roots" in sections
        if (roots) {
            libraryMetadataPolicyRevision++
            rescheduleLibrary()
        }
        val updatesLibrary = sections.any { it.startsWith("media-library/") || it == "drive/file-annotations" }
        if (!updatesLibrary) return

        val updatesDetails = sections.any { it in setOf("media-library/roots", "media-library/screen-bindings",
            "media-library/tmdb-matches", "media-library/tmdb-artwork", "media-library/metatube-matches") }
        if (updatesDetails) {
            libraryMetadataLookup?.cancel()
            libraryEpisodeLookup?.cancel()
            clearRichLibraryDetails()
            clearLibraryAdultArtwork()
            libraryTmdbMisses.clear()
            libraryMetaTubeMisses.clear()
            libraryThePornDbMisses.clear()
        }
        libraryMatchRevision++
        WorkspaceWidget.refresh(getApplication())
        if (page == Page.Library) {
            showLibrary(access)
            if (access != playbackAccess()) return
            if (updatesDetails && location.libraryFileId != null) {
                selectLibrarySeason(librarySeason)
                loadLibraryAdultArtwork()
                fetchLibraryMetadata(access, batch = false)
            }
            if (roots) updateLibraryCache()
        }
    }

    private val state = ViewState()
    var accountProfiles by state.property<List<AccountProfile>>(emptyList())
        private set
    var addingAccount by state.property(false)
        private set
    var accountEmail by state.property<String?>(null)
        private set
    fun <T> observe(read: () -> T) = state.observe(read)

    private val transfer = LocalTransfers(application, api)
    private class TransferWork(
        val nameFromFirstFile: Boolean,
        val abandon: ((Boolean) -> Unit)?,
        val run: (TransferControl, (TransferProgress) -> Unit) -> Int,
        val durable: DurableDownload? = null,
        val pendingUpload: DurableUpload? = null,
        val sources: Set<String> = emptySet(),
    ) {
        var keepCheckpoint = false
        var cancelPending = false
    }
    private val transferQueue = linkedMapOf<String, TransferWork>()
    private data class ParkedTransfer(val record: LocalTransfer, val work: TransferWork)
    private val parkedTransfers = mutableMapOf<String, List<ParkedTransfer>>()
    private var activeTransfer: Pair<String, TransferControl>? = null
    private var activeTransferJob: Job? = null
    private val transferInstance = UUID.randomUUID().toString()
    private var playbackYield: TransferSession? = null
    private val prefs = application.appearancePreferences()
    private val listingCache = DriveListingCache(application)
    private data class Directory(val owner: String?, val parent: String, val favorites: Boolean)
    private var displayedDirectory by state.property<Directory?>(null)
    val hasDriveListing: Boolean get() = displayedDirectory != null
    private val recentDirectories = object : LruCache<Directory, List<CloudFile>>(4096) {
        override fun sizeOf(key: Directory, value: List<CloudFile>) = 1 + value.size
    }
    private val previewDisk = PreviewDiskCache(application, ::previewScope)
    val previews = CloudPreviews(disk = previewDisk,
        captureAccount = ::accountSession) { fileId -> io("links", "id" to fileId) as? JSONObject }
    val folderCovers = FolderCovers(application, previews, previewDisk, ::previewScope,
        captureAccount = ::accountSession,
        // A confirmed visit beats both stale stats and an older indexed listing, even when empty.
        // Legacy Core never advances the index watermark. Recheck its children on return
        // rather than treating the last folder visit as authoritative forever.
        visitedChildren = { id ->
            if (api.supportsCachedDriveListing) previewScope()?.let { listingCache.readAfterIndex(it, id) } else null
        },
        cachedChildren = { id -> if (api.supportsCachedDriveListing) api.cachedDriveListing(id) else null },
        listChildren = ::readDriveFolder)

    private fun previewScope() = accountSession()?.account?.dataScope
    private var restoreJob: Job? = null
    private var loadJob: Job? = null
    private val searchCatalogs = mutableMapOf<String, Deferred<List<CloudFile>>>()
    private val driveSearchCache by lazy { DriveSearchCache(application) }
    private val savedDriveSearches by lazy { SavedDriveSearches(application) }
    private val folderShortcuts by lazy { FolderShortcuts(application) }
    private val workspaceStore = DriveWorkspaceStore(application)
    private var workspaceOwner: String? = null
    var driveWorkspaces by state.property(DriveWorkspaces())
        private set
    private val mutationJournal by lazy { MutationJournal(application) }
    private val mutationRemote = DriveMutationRemote(
        read = { operation, argument ->
            if (argument == null) readWithRetry(operation) else readWithRetry(operation, argument)
        },
        write = { operation, arguments -> io(operation, *arguments) },
        route = { parent, excluded -> resolveFolderRoute(parent, excluded, verifyAllLinks = true) },
    )
    var mutationRunning by state.property(false)
        private set
    @Volatile private var stopMutation = false
    private val folderHistoryDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var recordedFolderLocation: WorkspaceLocation? = null
    var searchFiltersSupported by state.property<Boolean?>(null)
        private set
    private data class DriveSearchRead(val owner: String?, val time: Long, val rows: JSONArray?)
    private var driveSearchRead: Deferred<DriveSearchRead>? = null
    private var driveSearchMemory: DriveSearchRead? = null
    private var driveSearchNeedsRefresh = false
    private var driveSearchUnsupportedAt: Long? = null
    private var indexedSearchMetadata by state.property(false)
    private var driveSearchFailure: Pair<Long, String>? = null
    private var folderStatsJob: Job? = null
    private var scanToken: String? = null
    private var indexSync: Deferred<Unit>? = null
    private var indexToken: String? = null
    private var lastIndexSync: Long? = null
    var checkingLibraryIndex by state.property(false)
        private set
    private var visibleIndexStats = emptyMap<String, FolderStats.Complete>()
    private data class IndexFailure(val at: Long, val allowsScopedReads: Boolean)
    private var lastIndexFailure: IndexFailure? = null
    private data class ScopedStats(val value: FolderStats.Complete, var freshUntil: Long)
    private val scopedStats = object : LinkedHashMap<String, ScopedStats>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ScopedStats>?) = size > MAX_SCOPED_STATS
    }
    var syncingFolderIndex by state.property(false)
        private set
    private var loadGeneration = 0
    private var sessionGeneration = 0
    private val accountCache = DrawerAccountCache(application)
    private val watchHistory = WatchHistory(application)
    private val playbackQueues by lazy { PlaybackQueues(application) }
    private val screenBindings by lazy { ScreenBindings(application) }
    private val libraryStore by lazy { MediaLibraryStore(application) }
    private val libraryDb by lazy { LibraryDatabase.get(application) }
    private var searchGeneration = 0
    fun searchLibrary(term: String) {
        val access = playbackAccess() ?: return
        val generation = ++searchGeneration
        viewModelScope.launch {
            val result = try { withVerifiedAccountData { libraryDb.search(it,term) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            if (generation != searchGeneration || playbackAccess() != access || page != Page.Library) return@launch
            library?.let { it.shelves = it.shelves?.copy(search = result) }
            libraryTerm = term
        }
    }
    internal val tmdbCatalog by lazy { TmdbCatalog(application) }
    internal val metaTubeConfig by lazy { MetaTubeConfigStore(application) }
    internal val metaTubeMatches by lazy { MetaTubeMatchStore(application) }
    internal val thePornDbConfig by lazy { ThePornDbConfigStore(application) }
    internal val thePornDbMatches by lazy { ThePornDbMatchStore(application) }
    private val libraryCollections = LibraryCollectionStore(application)
    private val libraryScan = kotlinx.coroutines.sync.Mutex()
    private var libraryIncompleteSources: Set<String> = emptySet()
    private data class LibraryScanPreview(val revision: String, val snapshot: LibrarySnapshot)
    private var libraryScanPreviews: Map<String, LibraryScanPreview> = emptyMap()
    private var routeLibraryProgress by state.property<LibraryScanProgress?>(null)
    private var cacheLibraryProgress by state.property<LibraryScanProgress?>(null)
    val libraryScanProgress get() = cacheLibraryProgress ?: routeLibraryProgress
    private val mutableLibraryCacheStatus = MutableStateFlow(LibraryCacheStatus())
    internal val libraryCacheStatus = mutableLibraryCacheStatus.asStateFlow()
    private val cacheQueue = LibraryCacheQueue(viewModelScope)
    internal val libraryCacheQueue = cacheQueue.state
    private var libraryCacheRequest: LibraryCacheRequest? = null
    private var libraryCacheClearingSession: AccountSession? = null
    private var libraryCacheRun: Job? = null
    private data class LibraryInputs(
        val scope: LibraryPresentationScope, val tree: Pair<Long, Long>, val sources: List<String>,
    )
    private var lastLibraryInputs: LibraryInputs? = null

    private fun libraryInputs(access: PlaybackAccess, sources: List<LibrarySource>) = LibraryInputs(
        // Output revisions change during matching and must never schedule another pass.
        libraryPresentationScope(access).copy(matchRevision = 0, policyRevision = 0),
        listingCache.libraryRevision(access.owner), sources.map { it.revision },
    )

    internal fun watchLibraryProgress(app: DroidApplication) {
        viewModelScope.launch {
            LibraryScanNotification.watch(app, LibraryScanNotification.AUTOMATIC_ID,
                observe { routeLibraryProgress.takeIf { cacheLibraryProgress == null } })
        }
    }
    private var libraryFormatTarget: LibraryFormatTarget? = null
    private var libraryFormatLookup: Job? = null
    var libraryFormat by state.property<LibraryFormatResult?>(null)
        private set
    var library by state.property<LibraryPresentation?>(null)
        private set
    var firstLibraryPage by state.property<LibraryHomePage?>(null)
        private set
    var firstLibraryDetail by state.property<LibraryPresentation?>(null)
        private set
    private var pendingHomeWork: WorkspaceLocation? = null
    private var homeWrite: Job? = null
    private fun homePageKey() = AppLanguages.locale.toLanguageTag() + "/" + libraryLanguage() +
        "/" + excludedCategories.sortedBy { it.name }.joinToString(",")

    internal fun saveHomePage(data: LibraryPresentation, shelves: List<LibraryEpisodeShelf>) {
        if (data !== library || data.contentRevision < 0 || location.libraryBrowse != null) return
        val locale = homePageKey()
        homeWrite?.cancel()
        homeWrite = viewModelScope.launch {
            delay(180)
            if (library !== data || playbackAccess()?.owner != data.owner) return@launch
            try {
                withVerifiedAccountData { LibraryHomePage.save(libraryDb, data, locale, shelves) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* A derived first page can always be rebuilt. */ }
        }
    }

    internal fun openHomeWork(owner: String, id: String) {
        val access = playbackAccess()?.takeIf { it.owner == owner } ?: return
        if (page != Page.Library || location.libraryFileId != null) return
        if (library != null) return openLibraryWork(id)
        val scope = libraryPresentationScope(access)
        val route = location.copy(libraryFileId = id, parent = location)
        navigate(route)
        pendingHomeWork = route
        viewModelScope.launch {
            val detail = try {
                withVerifiedAccountData { current ->
                    val work = LibraryHomePage.work(libraryDb, current, id, screenBindings.read(current))
                        ?: return@withVerifiedAccountData null
                    val ids = work.media.mapTo(hashSetOf()) { it.file.id }
                    val tmdb = tmdbCatalog.library(current, scope.language, ids)
                    val queue = playbackQueues.read(current)
                    val (history, finished) = watchHistory.shelf(current, libraryWatchEvidence(watchHistory.cached(access.stamp?.account?.coreOwner),
                        watchHistory.localRecords(current), queue))
                    LibraryPresentation(current, emptyList(), listOf(work), emptyMap(), history, false,
                        finishedLocally = finished, currentQueueFile = queue?.current, tmdb = tmdb.works,
                        tmdbLinks = tmdb.links, tmdbArtwork = tmdb.artwork, tmdbManualFiles = tmdb.manualFiles,
                        metadataPolicyRevision = scope.policyRevision, categoryOverrides = screenBindings.categories(current))
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            if (location === route && library == null && playbackAccess() == access &&
                libraryPresentationScope(access) == scope) firstLibraryDetail = detail
        }
    }

    private var displayedLibraryScope: LibraryPresentationScope? = null
    var excludedCategories by state.property(LibraryCategory.entries.filterTo(mutableSetOf()) {
        it.name in prefs.getStringSet("library_excluded_categories", emptySet()).orEmpty()
    }.toSet())
        private set

    fun excludeCategories(value: Set<LibraryCategory>) {
        firstLibraryPage = null
        excludedCategories = value
        if (libraryCategory in value) libraryCategory = LibraryCategory.All
        prefs.edit().putStringSet("library_excluded_categories", value.map { it.name }.toSet()).apply()
    }

    var libraryCategory by state.property(LibraryCategory.All)
    var libraryLabel by state.property<MediaLabel?>(null)
    var libraryRandomSeed by state.property<Long?>(null)
    var libraryTerm by state.property("")
    var libraryBrowseSort by state.property(LibraryBrowseSort.Added)
    var libraryBrowseDescending by state.property(true)
    var libraryNsfwExpanded by state.property(prefs.getBoolean(LIBRARY_NSFW_EXPANDED_DEFAULT, false))
    var libraryNsfwInWatching by state.property(prefs.getBoolean(LIBRARY_NSFW_IN_WATCHING, false))
        private set
    var libraryNsfwOrganization by state.property(LibraryBrowsePresentation.load(prefs))
        private set
    var libraryNsfwFilter by state.property(LibraryNsfwFilter())
    var librarySeason by state.property<Int?>(null)
        private set
    var libraryEpisodes by state.property<Map<Int, TmdbEpisode>>(emptyMap())
        private set
    private var libraryEpisodeLookup: Job? = null
        private set
    private var libraryMetadataLookup: Job? = null
    private var libraryMetadataLookupIsBatch = false
    private var libraryDetailsLookup: Job? = null
    private var libraryTmdbAction: Job? = null
    private var libraryRichTarget: Pair<LibraryTmdbScope, TmdbIdentity>? = null
    var libraryRichDetails by state.property<TmdbDetails?>(null)
        private set
    var libraryRichLoading by state.property(false)
        private set
    var libraryMatchLoading by state.property(false)
        private set
    var libraryMetaTubeMatch by state.property<MetaTubeMatch?>(null)
        private set
    var libraryMetaTubeCover by state.property<Bitmap?>(null)
        private set
    var libraryMetaTubeLoading by state.property(false)
        private set
    private var libraryThePornDbCover by state.property<Bitmap?>(null)
    private var libraryThePornDbLoading by state.property(false)
    val libraryAdultCover get() = libraryThePornDbCover ?: libraryMetaTubeCover
    val libraryAdultArtworkLoading get() = libraryThePornDbLoading || libraryMetaTubeLoading
    private var libraryAdultArtworkLookup: Job? = null
    private var libraryMatchRevision = 0
    internal fun recordLibraryMatch() { libraryMatchRevision++ }
    @Volatile internal var libraryMetadataPolicyRevision = 0
        private set
    private data class LibraryRichCacheKey(val owner: String, val language: String, val epoch: Int, val identity: TmdbIdentity)
    private val libraryRichCache = LruCache<LibraryRichCacheKey, Pair<Long, TmdbDetails>>(8)
    internal val libraryTmdbMisses = RecentMisses<Triple<String, String, Pair<TmdbQuery, String?>>>()
    internal val libraryMetaTubeMisses = RecentMisses<Triple<String, Int, String>>()
    internal val libraryThePornDbMisses = RecentMisses<Triple<String, Int, String>>()
    private data class LibraryTmdbSeason(val owner: String, val language: String, val epoch: Int,
                                         val identity: TmdbIdentity, val season: Int)
    private val libraryTmdbSeasons = android.util.LruCache<LibraryTmdbSeason, Map<Int, TmdbEpisode>>(16)

    var savedVideoQueue by state.property<VideoQueue?>(null)
        private set
    var watchRecords by state.property<List<WatchRecord>>(emptyList())
        private set
    var cachedWatchRecords by state.property(false)
        private set
    var nextWatchPage by state.property<String?>(null)
        private set
    private val watchPageTokens = mutableSetOf<String>()
    private var displayedWatchOwner: String? = null
    private var accountRequest: Deferred<Unit>? = null
    private var accountReadAt: Long? = null
    private var favoritesRequest: Deferred<List<CloudFile>>? = null
    private var favoritesReadAt: Long? = null
    private var favoritesOwner: String? = null
    private var favoritesRevision = 0L
    private var favoritesCacheWrite: Job? = null
    private var signingOut = false
    private val driveRoot get() = Folder("", appString(R.string.drawer_files))
    private val home = WorkspaceLocation(Page.Files)
    private val libraryHome = WorkspaceLocation(Page.Library)

    var signedIn by state.property(false)
        private set
    var starting by state.property(true)
        private set
    var signInRequired by state.property(false)
        private set

    var renewingSession by state.property(false)
        private set
    var location by state.property(home)
        private set
    var fileReveal by state.property<FileReveal?>(null)
        private set
    var entries by state.property<List<CloudFile>>(emptyList())
        private set
    var records by state.property<List<JSONObject>>(emptyList())
        private set
    var taskTab by state.property(TaskTab.Cloud)
        private set
    var localTransfers by state.property<List<LocalTransfer>>(emptyList())
        private set
    var drawerAccount by state.property<DrawerAccountData?>(null)
        private set
    var drawerFavorites by state.property<List<CloudFile>>(emptyList())
        private set
    var drawerFavoritesLoaded by state.property(false)
        private set
    var drawerFavoritesLoading by state.property(false)
        private set
    var drawerFavoritesError by state.property<String?>(null)
        private set
    var drawerQuota by state.property(DrawerQuotaPreferences.read(prefs))
        private set
    var selected by state.property<Set<String>>(emptySet())
        private set
    var query by state.property("")
        private set
    var searchStatus by state.property<DriveSearchStatus?>(null)
        private set
    private var folderStatsEnabled by state.property(prefs.getBoolean(DRIVE_FOLDER_STATS, true))
    var presentation by state.property(DrivePresentation.load(prefs).available(folderStatsEnabled))
        private set
    val canScanFolders: Boolean get() = folderStatsEnabled && location.search == null && (page == Page.Files || page == Page.Favorites)
    val hasListingFolderStats: Boolean
        get() = canScanFolders || (folderStatsEnabled && indexedSearchMetadata && location.search?.indexed == true)
    val listingPresentation: DrivePresentation get() = presentation.available(hasListingFolderStats)
    var loading by state.property(false)
        private set
    var loadError by state.property<String?>(null)
        private set
    var busy by state.property<String?>(null)
        private set
    // Separate deliveries even for consecutive identical messages.
    class Notice(val message: String, val createdAt: Long = SystemClock.elapsedRealtime())
    var pendingNotice by state.property<Notice?>(null)
        private set
    var notice: String?
        get() = pendingNotice?.message
        set(value) { pendingNotice = value?.let { Notice(it) } }

    fun acknowledge(event: Notice) {
        if (pendingNotice === event) pendingNotice = null
    }
    var authError by state.property<String?>(null)
        private set
    var canRetrySession by state.property(false)
        private set
    var challenge by state.property<String?>(null)
        private set
    var showThumbnails by state.property(prefs.getBoolean(APPEARANCE_THUMBNAILS, true))
        private set
    var startupPage by state.property(prefs.startupPage())
        private set
    var coverRevision by state.property(0)
        private set
    private val appearanceChanges = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            APPEARANCE_THUMBNAILS -> showThumbnails = prefs.getBoolean(APPEARANCE_THUMBNAILS, true)
            APPEARANCE_STARTUP_PAGE -> startupPage = prefs.startupPage()
            "drive_view", "drive_group", "drive_sort", "drive_descending" ->
                presentation = DrivePresentation.load(prefs).available(folderStatsEnabled)
            "library_excluded_categories" -> {
                val names = prefs.getStringSet(key, emptySet()).orEmpty()
                excludedCategories = LibraryCategory.entries.filterTo(mutableSetOf()) { it.name in names }
                if (libraryCategory in excludedCategories) libraryCategory = LibraryCategory.All
                firstLibraryPage = null
            }
            LIBRARY_NSFW_IN_WATCHING -> libraryNsfwInWatching = prefs.getBoolean(LIBRARY_NSFW_IN_WATCHING, false)
            LIBRARY_NSFW_EXPANDED_DEFAULT -> libraryNsfwExpanded = prefs.getBoolean(LIBRARY_NSFW_EXPANDED_DEFAULT, false)
            TMDB_METADATA_LANGUAGE -> viewModelScope.launch {
                reloadLibraryMetadata()
                WorkspaceWidget.refresh(getApplication<Application>())
            }
            ADULT_METADATA_ENABLED -> refreshMetaTubeConfiguration(alsoThePornDb = true)
            DrawerQuotaPreferences.VISIBLE_KEY, DrawerQuotaPreferences.DENSITY_KEY -> drawerQuota = DrawerQuotaPreferences.read(prefs)
            DRIVE_FOLDER_STATS -> {
                folderStatsEnabled = prefs.getBoolean(DRIVE_FOLDER_STATS, true)
                if (!folderStatsEnabled) {
                    stopFolderStats()
                    invalidateIndexSync()
                    entries = entries.map { if (it.folderStats != null) it.copy(folderStats = null) else it }
                    applyPresentation(presentation)
                } else if (signedIn && !loading && loadError == null && canScanFolders) refresh()
                if (signedIn && indexedSearchMetadata && location.search?.indexed == true) {
                    // Folder totals and content timestamps affect both ordering and the page cursor.
                    location.search?.resetPagination()
                    refresh()
                }
            }
        }
    }

    val page: Page get() = location.page
    val folder: Folder get() = location.folder?.takeIf { page == Page.Files } ?: driveRoot
    val shareBrowser: ShareBrowser? get() = location.share
    val supportsShareBrowsing: Boolean get() = api.supportsShareBrowsing
    val chosen: List<CloudFile> get() = entries.filter { it.id in selected }
    private var visibleCache: VisibleEntries? = null
    val visibleEntries: List<CloudFile> get() {
        if (location.search != null) return entries
        val options = listingPresentation
        val cached = visibleCache
        if (cached != null && cached.source === entries && cached.query == query &&
            cached.sort == options.sort && cached.descending == options.descending
        ) return cached.result
        return options.sorted(entries, query).also { sorted ->
            visibleCache = VisibleEntries(entries, query, options.sort, options.descending, sorted)
        }
    }

    private data class VisibleEntries(
        val source: List<CloudFile>, val query: String, val sort: FileSort, val descending: Boolean,
        val result: List<CloudFile>,
    )

    fun applyPresentation(options: DrivePresentation) {
        presentation = options.available(folderStatsEnabled)
        val tab = currentWorkspaceTab()
        if (tab != null) saveWorkspace(driveWorkspaces.update(tab.copy(presentation = presentation)))
        else presentation.save(prefs)
        location.search?.let {
            it.resetPagination()
            refresh()
        }
    }

    fun folderCover(file: CloudFile): FolderCoverRequest {
        val selected = folderCovers.selection(file)
        return FolderCoverRequest(file, selected, folderCovers.key(file, selected))
    }

    fun applyFolderCover(folder: CloudFile, selection: List<FolderCoverItem>) {
        folderCovers.setSelection(folder, selection)
        coverRevision++
    }

    fun refreshFromUi() {
        if (busy != null) return
        if (page == Page.Library) loadDrawerAccount()
        if (location.search != null) {
            discardSearchCatalog()
            location.search?.cursors?.clear()
            refresh(forceSearch = true)
            return
        }
        if (page != Page.Files || presentation.view != DriveView.Icons) {
            refresh(freshStats = true, userInitiatedLibraryScan = page == Page.Library)
            return
        }
        val original = location
        val keys = entries.asSequence().filter(CloudFile::folder).map { folderCover(it).key }.toList()
        viewModelScope.launch {
            folderCovers.invalidate(keys)
            if (location == original) {
                coverRevision++
                refresh(freshStats = true)
            }
        }
    }

    init {
        viewModelScope.launch { accountDataSync.watch() }
        prefs.registerOnSharedPreferenceChangeListener(appearanceChanges)
        viewModelScope.launch { TmdbCatalog.revision.drop(1).collect { reloadLibraryMetadata() } }
        viewModelScope.launch { MetaTubeConfigStore.revision.drop(1).collect { refreshMetaTubeConfiguration() } }
        viewModelScope.launch { ThePornDbConfigStore.revision.drop(1).collect { refreshThePornDbConfiguration() } }
        application.appPrivacy.let { privacy ->
            viewModelScope.launch {
                var wasLocked = privacy.state.value.locked
                privacy.state.collect { state ->
                    if (state.locked) {
                        cancelOpening()
                        cacheQueue.clear()
                        if (libraryCacheStatus.value.running) cancelLibraryCache(discard = false)
                        libraryMetadataLookup?.cancel()
                        libraryEpisodeLookup?.cancel()
                        clearRichLibraryDetails()
                        clearLibraryAdultArtwork()
                        AdultArtwork.clear()
                        libraryNsfwExpanded = prefs.getBoolean(LIBRARY_NSFW_EXPANDED_DEFAULT, false)
                        libraryNsfwFilter = LibraryNsfwFilter()
                        library?.let { library = it.copy(metaTube = emptyMap(), thePornDb = emptyMap()) }
                    } else if (wasLocked) {
                        if (location.libraryFileId != null) selectLibrarySeason(librarySeason)
                        refreshMetaTubeConfiguration(alsoThePornDb = true)
                    }
                    wasLocked = state.locked
                }
            }
        }
        viewModelScope.launch {
            WatchHistory.deviceChanged.collect { owner ->
                if (page == Page.Library) playbackAccess()?.takeIf { it.owner == owner }?.let(::refreshLibraryPlayback)
            }
        }
        viewModelScope.launch {
            PlaybackQueues.changed.collect { owner ->
                if (signedIn && page == Page.WatchHistory && owner == driveActivityOwner()) refreshSavedQueue()
                if (page == Page.Library) playbackAccess()?.takeIf { it.owner == owner }?.let(::refreshLibraryPlayback)
            }
        }
        viewModelScope.launch {
            WatchReporter.changed.collect { owner ->
                if (signedIn && page == Page.WatchHistory && owner == displayedWatchOwner) refresh()
                if (page == Page.Library) playbackAccess()?.takeIf { it.stamp?.account?.coreOwner == owner }?.let(::refreshLibraryPlayback)
            }
        }
        viewModelScope.launch {
            DriveSearchCache.cleared.drop(1).collect {
                resetDriveSearch()
                val search = location.search
                if (search != null && search.indexed && (query.isNotBlank() || search.filters.isActive)) {
                    loadJob?.cancel()
                    loadGeneration++
                    loading = false
                    entries = emptyList()
                    search.resetPagination()
                    clearSelection()
                    searchStatus = DriveSearchStatus(0, complete = false)
                }
            }
        }
        viewModelScope.launch {
            observe { starting to driveActivityOwner() }.collectLatest { (restoring, owner) ->
                WorkspaceWidget.refresh(application)
                if (!restoring) {
                    if (!ScheduledBackupJob.schedule(application, owner) && owner != null) {
                        BackupSettings(application).record(owner, BackupReport(BackupResult.System))
                    }
                    rescheduleLibrary()
                }
            }
        }
        viewModelScope.launch {
            application.awaitCore()
            if (CoreRuntime.active != null) restoreSession() else starting = false
        }
    }

    suspend fun awaitSession(): AccountSession? {
        observe { starting }.first { !it }
        return accountSession()?.takeIf { signedIn }
    }

    fun restoreSession() {
        if (CoreRuntime.active == null) return
        if (restoreJob?.isActive == true || signedIn || busy != null) return
        starting = true
        canRetrySession = false
        authError = null
        restoreJob = viewModelScope.launch {
            try {
                val session = withContext(Dispatchers.IO) {
                    val profile = accounts.selectedProfile()
                    val restored = try {
                        accounts.restore(transferHistory, api::sessionCall)
                    } catch (error: CloudError) {
                        if (error.code != "auth" || profile == null) throw error
                        null
                    }
                    restored ?: profile?.let(::retryAccountPassword)
                }
                readAccountProfiles()
                val restored = session != null
                if (restored) {
                    localTransfers = transferHistory.load()
                    restoreDrawerAccount()
                    restoreDurableDownloads()
                }
                signedIn = restored
                if (signedIn) {
                    restoreDriveWorkspace()
                    refresh()
                    verifyWorkspaceRoute()
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                authError = error.message
                challenge = (error as? CloudError)?.challenge
                canRetrySession = challenge == null && (error as? CloudError)?.code != "auth"
                runCatching { readAccountProfiles() }
            } finally {
                // Only renewal of an already open workspace can retain a screen on failure.
                signInRequired = false
                starting = false
                if (signedIn) loadDrawerAccount()
            }
        }
    }

    override fun onCleared() {
        stopFolderStats()
        invalidateIndexSync()
        discardTransfers()
        parkedTransfers.values.flatten().forEach { releaseTransfer(it.work.abandon) }
        parkedTransfers.clear()
        prefs.unregisterOnSharedPreferenceChangeListener(appearanceChanges)
        super.onCleared()
    }

    fun clearAuthError() {
        authError = null
        challenge = null
    }

    fun useLoginForm() {
        canRetrySession = false
        clearAuthError()
    }

    // Back from Add account should restore the prompt, not silently retry an expired session.
    private data class PreviousLogin(
        val expired: Boolean, val retry: Boolean, val error: String?, val challenge: String?,
    )
    private var previousLogin: PreviousLogin? = null

    fun beginAccountLogin() {
        if (busy != null || starting || addingAccount) return
        previousLogin = if (signedIn) null else PreviousLogin(signInRequired, canRetrySession, authError, challenge)
        signInRequired = false
        addingAccount = true
        useLoginForm()
    }

    fun cancelAccountLogin() {
        if (busy != null || starting) return
        val previous = previousLogin
        previousLogin = null
        addingAccount = false
        clearAuthError()
        if (signedIn) return
        if (previous == null) return restoreSession()
        signInRequired = previous.expired
        canRetrySession = previous.retry
        authError = previous.error
        challenge = previous.challenge
    }

    fun switchAccount(id: String) {
        if (accountSession()?.account?.id == id && signedIn) {
            cancelAccountLogin()
            return
        }
        changeAccount(appString(R.string.model_account_switching)) {
            val sessions = accounts
            try {
                sessions.select(id, transferHistory, api::sessionCall)
            } catch (error: CloudError) {
                if (error.code != "auth") throw error
                val profile = sessions.profiles().firstOrNull { it.id == id } ?: throw error
                retryAccountPassword(profile) ?: throw error
            }
        }
    }

    private suspend fun readAccountProfiles() {
        val sessions = accounts
        val (profiles, selected) = withContext(Dispatchers.IO) { sessions.profiles() to sessions.selectedProfile() }
        accountProfiles = profiles
        accountEmail = selected?.email
    }

    private fun passwordStore(profile: AccountProfile) = DeviceSignInStore.forAccount(getApplication(), profile)

    private fun retryAccountPassword(profile: AccountProfile): AccountSession? {
        val credentials = passwordStore(profile)
        val saved = credentials.takeForRetry() ?: return null
        if (profile.email?.equals(saved.email, ignoreCase = true) == false ||
            profile.email == null && profile.dataScope != TransferHistory.accountScope(saved.email)
        ) return null
        val result = accounts.login(saved.email, saved.password, transferHistory,
            api::sessionCall, profile)
        runCatching { credentials.save(saved.email, saved.password) }
        return result
    }

    fun login(email: String, password: String, remember: Boolean = false, onSuccess: () -> Unit) {
        if (busy != null || starting) return
        val loginEmail = email.trim()
        val expected = accountProfiles.firstOrNull {
            !addingAccount && it.email == accountEmail &&
                (it.email == loginEmail || it.legacy && it.dataScope == TransferHistory.accountScope(loginEmail))
        }
        changeAccount(appString(R.string.model_signing_in), showLoginOnFailure = true, onSuccess = onSuccess) {
            val result = accounts.login(loginEmail, password, transferHistory, api::sessionCall, expected)
            val stored = runCatching {
                val credentials = passwordStore(result.account)
                credentials.clear()
                if (remember) credentials.save(loginEmail, password)
            }.isSuccess
            if (!stored) withContext(Dispatchers.Main) { notice = appString(R.string.model_password_save_failed) }
            result
        }
    }

    private fun stopAccountWork() {
        cancelOpening()
        dropLibraryReminders()
        ScheduledBackupJob.schedule(getApplication(), null)
        sessionGeneration++
        signingOut = true
        signedIn = false
        cacheQueue.clear()
        if (libraryCacheStatus.value.running) cancelLibraryCache(discard = false)
        libraryCacheRequest = null
        libraryCacheClearingSession = null
        setLibraryCacheStatus(LibraryCacheStatus())
        LibraryScanNotification.clearResult(getApplication())
        WorkspaceWidget.refresh(getApplication<Application>())
        forgetWorkspaceView()
        resetDrawerAccount()
        resetDrawerFavorites()
        resetDriveSearch()
        discardSearchCatalog()
        loadJob?.cancel()
        loadGeneration++
        loading = false
        clearContent()
        invalidateIndexSync()
        watchPageTokens.clear()
        recentDirectories.evictAll()
        previews.clearMemory()
        folderCovers.clearMemory()
        PreviewWarmupService.stopForAccountChange(getApplication())
        TransferService.stop(getApplication())
        InAppPlayback.closeCloudPlayback()
        accounts.unpublish()
        location = home
        taskTab = TaskTab.Cloud
        loadError = null
        notice = null
    }

    private fun changeAccount(
        label: String, showLoginOnFailure: Boolean = false,
        signingOff: Boolean = false,
        onSuccess: () -> Unit = {}, change: suspend () -> AccountSession?,
    ) {
        if (busy != null || starting) return
        busy = label
        signInRequired = false
        clearAuthError()
        val previous = accountSession()?.account?.dataScope
        if (previous != null) parkUnstartedTransfers(previous)
        stopAccountWork()
        val detached = discardTransfers()
        viewModelScope.launch {
            try {
                activeTransferJob?.join()
                detached.forEach { it.join() }
                val session = withContext(Dispatchers.IO) { change() }
                readAccountProfiles()
                localTransfers = emptyList()
                addingAccount = false
                canRetrySession = false
                if (session != null) {
                    reopenAccountWork(session)
                    onSuccess()
                } else if (signingOff && previous != null) {
                    parkedTransfers.remove(previous).orEmpty().forEach { releaseTransfer(it.work.abandon) }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                authError = error.message
                challenge = (error as? CloudError)?.challenge
                runCatching { readAccountProfiles() }
                accountSession()?.let { restored ->
                    reopenAccountWork(restored)
                    if (!showLoginOnFailure) {
                        addingAccount = false
                        notice = error.message
                    }
                }
            } finally {
                if (!addingAccount || signedIn) previousLogin = null
                signingOut = false
                busy = null
                if (signedIn) {
                    startNextTransfer()
                    refresh()
                    verifyWorkspaceRoute()
                }
            }
        }
    }

    fun logout() {
        changeAccount(appString(R.string.model_signing_out), signingOff = true) {
            var removedScope: String? = null
            accounts.signOut(transferHistory, api::sessionCall) { profile ->
                removedScope = profile.dataScope
                passwordStore(profile).clear()
                transfer.durableDownloads.discardOwner(profile.dataScope)
                transfer.durableUploads.discard(profile.dataScope)
                BackupSettings(getApplication()).forget(profile.dataScope)
                accountCache.clear(profile.dataScope)
                driveSearchCache.clear(profile.dataScope)
                savedDriveSearches.clear(profile.dataScope)
                mutationJournal.clear(profile.dataScope)
                folderShortcuts.clear(profile.dataScope)
                workspaceStore.clear(profile.dataScope)
                watchHistory.forget(profile.coreOwner, profile.dataScope)
                playbackQueues.forget(profile.dataScope)
                screenBindings.clear(profile.dataScope)
                libraryStore.clear(profile.dataScope)
                FolderCoverSelections(getApplication()).forget(profile.dataScope)
                tmdbCatalog.forget(profile.dataScope)
                metaTubeMatches.forget(profile.dataScope)
                thePornDbMatches.forget(profile.dataScope)
                LibraryArtworkStore(getApplication(), profile.dataScope).clear()
                libraryCollections.forget(profile.dataScope)
                runCatching { FollowedShares(getApplication()).clear(profile.dataScope) }
                SubtitleMemory(getApplication()).forget(profile.dataScope)
                OfflinePositions.forget(getApplication(), profile.dataScope)
                getApplication<Application>().deleteSharedPreferences("offline-danmaku-${digestKey(profile.dataScope)}")
                EpisodeSkips(getApplication()).forget(profile.dataScope)
                PlaybackMarkStore(getApplication()).forget(profile.dataScope)
                forgetDanmakuSeasons(getApplication(), profile.dataScope)
                runCatching { playbackDisk.forget(profile.dataScope) }
            }
            removedScope?.let { accountDataSync.forget(it) }
            null
        }
    }

    private fun parkUnstartedTransfers(owner: String) {
        val parked = localTransfers.mapNotNull { record ->
            val work = transferQueue[record.id] ?: return@mapNotNull null
            if (work.durable != null || work.pendingUpload != null || work.cancelPending || activeTransfer?.first == record.id ||
                record.status !in setOf(TransferStatus.Queued, TransferStatus.Paused, TransferStatus.Failed)
            ) return@mapNotNull null
            transferQueue.remove(record.id)
            ParkedTransfer(record, work)
        }
        if (parked.isNotEmpty()) parkedTransfers[owner] = parked
    }

    private suspend fun reopenAccountWork(session: AccountSession) {
        localTransfers = transferHistory.load()
        restoreDrawerAccount()
        restoreDurableDownloads()
        val parked = parkedTransfers.remove(session.account.dataScope).orEmpty()
        parked.forEach { transferQueue[it.record.id] = it.work }
        localTransfers = (parked.map { it.record } + localTransfers).distinctBy { it.id }.sortedByDescending { it.startedAt }
        signedIn = true
        restoreDriveWorkspace()
        parked.filter { it.record.status == TransferStatus.Queued }.forEach { watchTransfer(it.record.tab, it.record.id) }
    }

    fun loadMoreWatchHistory() {
        if (page == Page.WatchHistory && nextWatchPage != null && !loading) refresh(moreHistory = true)
    }

    private suspend fun refreshWatchHistory(append: Boolean) {
        if (!append) refreshSavedQueue()
        val token = if (append) nextWatchPage ?: return else null
        val owner = withContext(Dispatchers.IO) {
            if (!api.supportsWatchHistory) throw CloudError("unsupported", appString(R.string.watch_update_core))
            api.watchOwner()
        }
        if (append && owner != displayedWatchOwner) throw CloudError("owner_changed", appString(R.string.watch_owner_changed))
        if (!append) {
            watchPageTokens.clear()
            nextWatchPage = null
            if (watchRecords.isEmpty() || owner != displayedWatchOwner) watchRecords = watchHistory.cached(owner)
            cachedWatchRecords = watchRecords.isNotEmpty()
            displayedWatchOwner = owner
        }
        val page = withContext(Dispatchers.IO) { api.watchPage(owner, token) }
        val rows = if (append) watchRecords + page.events else page.events
        watchRecords = rows.distinctBy(WatchRecord::fileId)
        cachedWatchRecords = false
        if (token != null) watchPageTokens.add(token)
        nextWatchPage = page.next?.takeUnless(watchPageTokens::contains)
        if (!append) {
            watchHistory.cacheFirstPage(owner, watchRecords)
            WorkspaceWidget.refresh(getApplication<Application>())
        }
    }

    private var openingJob: Job? = null
    var openingPlayback by state.property(false)
        private set

    fun cancelOpening() {
        val job = openingJob ?: return
        openingJob = null
        openingPlayback = false
        busy = null
        job.cancel()
    }

    // Bind lookup, link resolution and retry to the originating session and route.
    fun <T> opening(
        host: LifecycleOwner, action: suspend () -> T, retry: ((String) -> Unit)? = null, complete: (T) -> Unit,
    ) {
        val lifecycle = host.lifecycle
        val privacy = getApplication<DroidApplication>().appPrivacy
        fun visible() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !privacy.state.value.locked
        if (!visible()) return
        cancelOpening()
        if (!signedIn || busy != null) return
        val stamp = accountSession()
        val route = location
        lateinit var job: Job
        val observer = object : DefaultLifecycleObserver {
            override fun onPause(owner: LifecycleOwner) {
                if (openingJob === job) cancelOpening()
            }
        }
        job = viewModelScope.launch(AccountSessions.bind(stamp), start = CoroutineStart.LAZY) {
            val me = currentCoroutineContext()[Job]
            fun current() = openingJob === me && visible() && signedIn && accountSession() == stamp && location === route
            fun release() {
                if (openingJob === me) {
                    openingJob = null
                    openingPlayback = false
                    busy = null
                }
            }
            try {
                val result = action()
                ensureActive()
                if (current()) {
                    release()
                    try { complete(result) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { notice = error.message ?: appString(R.string.model_action_failed) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!current()) return@launch
                val message = error.message ?: appString(R.string.model_action_failed)
                when ((error as? CloudError)?.code) {
                    "auth" -> expireSession(message)
                    "request", "connect", "timeout", "unavailable" ->
                        if (retry != null) retry(message) else notice = message
                    else -> notice = message
                }
            } finally {
                lifecycle.removeObserver(observer)
                release()
            }
        }
        lifecycle.addObserver(observer)
        openingJob = job
        openingPlayback = true
        busy = appString(R.string.ui_loading_link)
        job.start()
    }

    fun playbackLinks(host: LifecycleOwner, file: CloudFile, retry: ((String) -> Unit)? = null, complete: (JSONObject, WatchStart) -> Unit) {
        val fromHistory = page == Page.WatchHistory
        opening(host, { resolvePlaybackStart(file, fromHistory) }, retry) { (links, start) ->
            complete(links, start)
        }
    }

    private suspend fun resolvePlaybackStart(file: CloudFile, fromHistory: Boolean,
                                             libraryResume: WatchRecord? = null): Pair<JSONObject, WatchStart> {
        val deviceAccount = transferHistory.verifiedAccountScope()
        val deviceScope = transferHistory.currentAccountScope()
        val knownOwner = displayedWatchOwner
        val known = watchRecords.firstOrNull { it.fileId == file.id }
        val hint = libraryResume?.takeIf { it.fileId == file.id && !it.finished && it.resumeMs > 0L }
        fun fallback(owner: String?, warning: Int): WatchStart {
            val cached = known?.takeIf { owner != null && owner == knownOwner }
                ?: watchHistory.cached(owner).firstOrNull { it.fileId == file.id }
            return WatchStart(hint?.resumeMs ?: cached?.resumeMs ?: watchHistory.legacyPosition(deviceAccount, file.id),
                false, warning, owner, durationMs = hint?.durationMs ?: cached?.durationMs)
        }
        val owner = try {
            withContext(Dispatchers.IO) { if (api.supportsWatchHistory) api.watchOwner() else null }
        } catch (error: CloudError) {
            // A legacy session can still obtain a drive stream without a server user ID.
            // A cloud history entry must always resolve under its verified server owner.
            if (error.code != "owner_unavailable" || fromHistory || deviceScope == null) throw error
            val links = withContext(Dispatchers.IO) { api.deviceScopedPlaybackLinks(transferHistory, deviceScope, file.id) }
            return links to WatchStart(hint?.resumeMs ?: 0, false, R.string.watch_requires_signin,
                deviceScope = deviceScope, durationMs = hint?.durationMs)
        }
        if (owner == null) {
            if (fromHistory) throw CloudError("unsupported", appString(R.string.watch_update_core))
            val links = withContext(Dispatchers.IO) {
                if (deviceScope != null) api.deviceScopedPlaybackLinks(transferHistory, deviceScope, file.id)
                else api.call("links", "id" to file.id) as JSONObject
            }
            return links to fallback(null, R.string.watch_update_core)
                .copy(legacyScope = deviceAccount, deviceScope = deviceScope)
        }
        if (known != null && knownOwner != owner) throw CloudError("owner_changed", appString(R.string.watch_owner_changed))
        // Await progress independently of a blocking JNI call. A late response must never
        // move playback after its first frame, or hold up a usable stream indefinitely.
        val lookup = viewModelScope.async(Dispatchers.IO + AccountSessions.bind(AccountSessions.captureRequestSession(::accountSession))) { api.watchProgress(owner, file.id) }
        var retained = false
        try {
            val links = readWithRetry("links", "id" to file.id, "owner" to owner) as JSONObject
            val start = try {
                kotlinx.coroutines.withTimeoutOrNull(2_500L) {
                    val record = lookup.await()
                    val resume = resumeRecord(owner, hint, record, WatchReporter.lastReceipt)
                    WatchStart(resume?.resumeMs ?: watchHistory.legacyPosition(deviceAccount, file.id),
                        true, owner = owner, baselineMs = record?.positionMs,
                        durationMs = resume?.durationMs ?: record?.durationMs ?: hint?.durationMs ?: known?.durationMs)
                } ?: run {
                    val ticket = WatchLookups.retain(owner, file.id, lookup)
                    retained = true
                    fallback(owner, R.string.watch_resume_unavailable).copy(lookupTicket = ticket)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is CloudError && error.code in setOf("auth", "owner_changed", "owner_unavailable")) throw error
                fallback(owner, R.string.watch_resume_unavailable)
            }
            return links to start
        } finally {
            if (!retained) lookup.cancel()
        }
    }

    fun playbackAccess(): PlaybackAccess? = driveActivityOwner()?.let { PlaybackAccess(it, accountSession(), sessionGeneration) }

    suspend fun offlineDownloads(access: PlaybackAccess): List<OfflineDownload> {
        if (access != playbackAccess()) throw CancellationException()
        val downloads = withContext(Dispatchers.IO) { transfer.durableDownloads.offlineCandidates(access.owner) }
        if (access != playbackAccess()) throw CancellationException()
        return downloads
    }

    suspend fun readCloudPreview(access: PlaybackAccess, request: CloudPreview): JSONObject {
        if (access != playbackAccess()) throw CancellationException()
        val data = withContext(Dispatchers.IO + AccountSessions.bind(access.stamp)) {
            val value = when (request) {
                is CloudPreview.Magnet -> {
                    if (!api.supportsResourcePreview) throw CloudError("unsupported", "")
                    api.call("resource_preview", "url" to request.url)
                }
                is CloudPreview.Archive -> {
                    if (!api.supportsArchivePreview) throw CloudError("unsupported", "")
                    api.call("archive_preview", "id" to request.file, "directory" to request.directory,
                        "password" to request.password)
                }
                is CloudPreview.ArchiveProgress -> {
                    if (!api.supportsArchivePreview) throw CloudError("unsupported", "")
                    api.call("archive_progress", "task" to request.task)
                }
            }
            value as? JSONObject ?: error("Invalid preview response")
        }
        if (access != playbackAccess()) throw CancellationException()
        return data
    }

    private suspend fun rescheduleLibrary() {
        val app = getApplication<DroidApplication>()
        val access = playbackAccess()
        if (access == null) {
            LibraryFollowJob.schedule(app, null)
            return
        }
        val follows = try {
            withVerifiedAccountData { owner ->
                runCatching { libraryStore.read(owner).sources.any(LibrarySource::follow) }.getOrDefault(false) ||
                    runCatching { FollowedShares(app).hasEntries(owner) }.getOrDefault(false)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (access == playbackAccess()) LibraryFollowJob.schedule(app, access.owner.takeIf { follows })
    }

    private fun dropLibraryReminders() {
        val app = getApplication<DroidApplication>()
        driveActivityOwner()?.let {
            LibraryFollowJob.clear(app, it)
            LibraryFollowJob.clearShare(app, it)
        }
        LibraryFollowJob.schedule(app, null)
    }

    fun changeLibrarySource(
        access: PlaybackAccess, folder: Folder, include: Boolean = true, follow: Boolean? = null,
    ) {
        if (access != playbackAccess()) return
        libraryMetadataLookup?.cancel()
        work(appString(R.string.library_title), action = {
            withVerifiedAccountData { owner ->
                libraryStore.edit(owner) { data ->
                    val existing = data.sources.firstOrNull { it.folder.id == folder.id }
                    val next = when {
                        !include -> null
                        existing == null -> LibrarySource(folder, follow = follow == true)
                        follow != null && existing.follow != follow -> existing.copy(follow = follow, baseline = false,
                            revision = java.util.UUID.randomUUID().toString())
                        else -> existing
                    }
                    data.copy(sources = if (existing == null) data.sources + listOfNotNull(next)
                        else data.sources.flatMap { if (it.folder.id == folder.id) listOfNotNull(next) else listOf(it) })
                }
            }
        }) {
            if (access != playbackAccess()) return@work
            libraryMetadataPolicyRevision++
            val app = getApplication<DroidApplication>()
            if (!include || follow == false) LibraryFollowJob.clear(app, access.owner, folder.id)
            viewModelScope.launch {
                if (page == Page.Library && access == playbackAccess()) {
                    refresh(librarySourceId = folder.id.takeIf { include }, userInitiatedLibraryScan = include)
                }
                rescheduleLibrary()
            }
        }
    }

    fun changeLibraryExclusions(access: PlaybackAccess, source: LibrarySource, excluded: Set<String>) {
        if (access != playbackAccess() || source.folder.id in excluded) return
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        fun unlocked() = privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
        work(appString(R.string.library_excluded_folders), action = {
            withVerifiedAccountData { owner ->
                if (owner != access.owner || !unlocked()) return@withVerifiedAccountData false
                var changed = false
                libraryStore.edit(owner) { data ->
                    val saved = data.sources.firstOrNull { it.folder.id == source.folder.id }
                    if (saved == null || saved.revision != source.revision || saved.excludedFolderIds == excluded) {
                        return@edit data
                    }
                    changed = true
                    val updated = saved.copy(excludedFolderIds = excluded, indexRevision = null, otherParents = emptyMap(), baseline = false, revision = UUID.randomUUID().toString())
                        .withoutExcludedSubtrees()
                    data.copy(sources = data.sources.map { if (it.folder.id == source.folder.id) updated else it })
                }
                changed
            }
        }) { changed ->
            if (!changed || !unlocked() || access != playbackAccess()) return@work
            libraryMetadataPolicyRevision++
            libraryMetadataLookup?.cancel()
            libraryEpisodeLookup?.cancel()
            libraryScanPreviews = libraryScanPreviews - source.folder.id
            LibraryFollowJob.clear(getApplication(), access.owner, source.folder.id)
            WorkspaceWidget.refresh(getApplication<Application>())
            if (page == Page.Library) refresh(librarySourceId = source.folder.id, userInitiatedLibraryScan = true)
        }
    }

    internal suspend fun readCachedFileTreeFolder(access: PlaybackAccess, parent: String): List<CloudFile>? {
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = access == playbackAccess() && privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
        if (!current()) return null
        return withContext(Dispatchers.IO + AccountSessions.bind(access.stamp)) {
            readSavedDriveDirectory(access.owner, parent, preferIndex = true)
        }.takeIf { current() }
    }

    internal suspend fun librarySourcesForMetadataSettings(access: PlaybackAccess): List<LibrarySource> {
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
        if (access != playbackAccess() || !current()) return emptyList()
        val sources = withVerifiedAccountData { owner ->
            if (owner != access.owner || !current()) emptyList() else libraryStore.read(owner).sources
        }
        return sources.takeIf { current() && access == playbackAccess() }.orEmpty()
    }

    internal suspend fun updateLibraryMetadataPolicy(access: PlaybackAccess, folderId: String,
        policy: LibraryMetadataPolicy, expectedRevision: String? = null): Boolean {
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        fun unlocked() = privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
        if (access != playbackAccess() || !unlocked()) return false
        val operation = currentCoroutineContext()
        var changed = false
        val saved = withVerifiedAccountData { owner ->
            operation.ensureActive()
            if (owner != access.owner || !unlocked()) return@withVerifiedAccountData false
            var valid = false
            libraryStore.edit(owner) { data ->
                val source = data.sources.firstOrNull { it.folder.id == folderId } ?: return@edit data
                if (expectedRevision != null && source.revision != expectedRevision) return@edit data
                valid = true
                if (source.metadata == policy) return@edit data
                changed = true
                data.copy(sources = data.sources.map {
                    if (it.folder.id == folderId) it.copy(metadata = policy, revision = UUID.randomUUID().toString()) else it
                })
            }
            valid
        }
        if (saved && changed) {
            libraryMetadataPolicyRevision++
            libraryMetadataLookup?.cancel()
            libraryEpisodeLookup?.cancel()
            clearRichLibraryDetails()
            clearLibraryAdultArtwork()
            libraryTmdbMisses.clear()
            libraryMetaTubeMisses.clear()
            libraryThePornDbMisses.clear()
            WorkspaceWidget.refresh(getApplication<Application>())
            refreshLibraryAfterProviderChange(access)
        }
        return saved && unlocked() && access == playbackAccess()
    }

    fun readLibraryAnnotation(access: PlaybackAccess, fileId: String, complete: (MediaAnnotation) -> Unit) {
        if (access != playbackAccess()) return
        work(appString(R.string.library_annotation), action = {
            withVerifiedAccountData { owner -> libraryStore.read(owner).annotations[fileId] ?: MediaAnnotation() }
        }) { if (access == playbackAccess()) complete(it) }
    }

    fun writeLibraryAnnotation(access: PlaybackAccess, fileId: String, value: MediaAnnotation) {
        if (access != playbackAccess()) return
        work(appString(R.string.library_annotation), action = {
            withVerifiedAccountData { owner ->
                libraryStore.edit(owner) {
                    it.copy(annotations = if (value.empty) it.annotations - fileId else it.annotations + (fileId to value))
                }
            }
        }) {
            if (access == playbackAccess() && page == Page.Library) viewModelScope.launch { showLibrary(access) }
        }
    }

    fun selectLibraryCollection(choice: LibraryCollection, rule: LibraryRule? = null) {
        val access = playbackAccess() ?: return
        if (page != Page.Library) return
        work(appString(R.string.library_collections), action = {
            withVerifiedAccountData { owner -> libraryCollections.write(owner, choice, rule) }
        }) {
            if (access == playbackAccess() && page == Page.Library) viewModelScope.launch { showLibrary(access) }
        }
    }

    fun shuffleLibrary(enabled: Boolean) {
        if (page == Page.Library && playbackAccess() != null) {
            libraryRandomSeed = if (enabled) kotlin.random.Random.nextLong() else null
        }
    }

    suspend fun readLibraryClip(access: PlaybackAccess, id: String): Uri? {
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = access == playbackAccess() && page == Page.Library &&
            privacy?.state?.value?.locked != true && privacy?.accessEpoch == epoch
        if (!current() || !libraryClipLookup.tryLock()) return null
        try {
            val owner = access.stamp?.account?.coreOwner
            val response = withContext(Dispatchers.IO + AccountSessions.bind(access.stamp)) {
                val scoped = owner?.let { listOf("owner" to it) }.orEmpty()
                api.call("links", "id" to id, *scoped.toTypedArray()) as? JSONObject
            }
            if (!current() || response == null) return null
            return libraryClipSource(response)
        } finally {
            libraryClipLookup.unlock()
        }
    }

    internal fun libraryLanguage(): String = tmdbMetadataLanguage(getApplication<Application>())

    internal data class LibraryMetaTubeScope(
        val route: WorkspaceLocation, val access: PlaybackAccess, val privacyEpoch: Long?,
        val configuration: Int, val policyRevision: Int, val files: List<String>,
    )

    internal fun libraryMetaTubeScope(): LibraryMetaTubeScope? {
        val route = location
        val data = library?.takeIf { it.metadataPolicyRevision == libraryMetadataPolicyRevision } ?: return null
        val work = route.libraryFileId?.let(data::workContaining) ?: return null
        if (!work.metaTubeEligible || !work.metadata.allows(LibraryMetadataProvider.MetaTube)) return null
        val access = playbackAccess() ?: return null
        if (library?.owner != access.owner) return null
        val privacy = getApplication<Application>().appPrivacy
        return LibraryMetaTubeScope(route, access, privacy?.accessEpoch, MetaTubeConfigStore.revision.value,
            libraryMetadataPolicyRevision, work.media.map { it.file.id }).takeIf(::libraryMetaTubeCurrent)
    }

    internal fun libraryMetaTubeCurrent(scope: LibraryMetaTubeScope): Boolean {
        val app = getApplication<Application>()
        val privacy = app.appPrivacy
        return adultMetadataEnabled(app) && metaTubeConfig.active && scope.route === location &&
            scope.access == playbackAccess() && scope.configuration == MetaTubeConfigStore.revision.value &&
            scope.policyRevision == libraryMetadataPolicyRevision && scope.privacyEpoch == privacy?.accessEpoch &&
            privacy?.state?.value?.locked != true
    }

    private suspend fun metaTubeConnection(scope: LibraryMetaTubeScope): MetaTubeConnection {
        if (!libraryMetaTubeCurrent(scope)) throw CancellationException()
        val result = withContext(Dispatchers.IO) { metaTubeConfig.readActive() }
        if (!libraryMetaTubeCurrent(scope)) throw CancellationException()
        return result ?: throw MetaTubeFailure(401)
    }

    internal suspend fun searchMetaTube(scope: LibraryMetaTubeScope, query: String): List<MetaTubeCandidate> {
        val client = MetaTubeClient(metaTubeConnection(scope))
        val results = client.search(query)
        if (!libraryMetaTubeCurrent(scope)) throw CancellationException()
        return results
    }

    internal suspend fun applyMetaTube(scope: LibraryMetaTubeScope, candidate: MetaTubeCandidate) {
        val connection = metaTubeConnection(scope)
        val match = MetaTubeClient(connection).details(candidate)
        writeMetaTube(scope) { owner ->
            if (!metaTubeMatches.bind(owner, scope.files.first(), connection.endpoint, match, scope.configuration))
                throw CancellationException()
        }
        libraryMatchRevision++
        WorkspaceWidget.refresh(getApplication<Application>())
        if (libraryMetaTubeCurrent(scope)) {
            showLibrary(scope.access)
            selectLibrarySeason(librarySeason)
            loadLibraryAdultArtwork()
        }
    }

    internal suspend fun removeMetaTube(scope: LibraryMetaTubeScope) {
        val endpoint = metaTubeConnection(scope).endpoint
        writeMetaTube(scope) { owner ->
            if (!metaTubeMatches.unbind(owner, scope.files, endpoint, scope.configuration)) throw CancellationException()
        }
        libraryMatchRevision++
        WorkspaceWidget.refresh(getApplication<Application>())
        if (libraryMetaTubeCurrent(scope)) {
            showLibrary(scope.access)
            selectLibrarySeason(librarySeason)
            loadLibraryAdultArtwork()
        }
    }

    private suspend fun writeMetaTube(scope: LibraryMetaTubeScope, action: (String) -> Unit) {
        if (!libraryMetaTubeCurrent(scope)) throw CancellationException()
        val app = getApplication<Application>()
        val operation = currentCoroutineContext()
        withVerifiedAccountData { owner ->
            operation.ensureActive()
            if (owner != scope.access.owner || !adultMetadataEnabled(app) || scope.privacyEpoch != app.appPrivacy?.accessEpoch ||
                app.appPrivacy?.state?.value?.locked == true || MetaTubeConfigStore.revision.value != scope.configuration ||
                scope.policyRevision != libraryMetadataPolicyRevision) throw CancellationException()
            action(owner)
        }
    }

    private fun clearLibraryAdultArtwork() {
        libraryAdultArtworkLookup?.cancel()
        libraryAdultArtworkLookup = null
        libraryMetaTubeMatch = null
        libraryMetaTubeCover = null
        libraryMetaTubeLoading = false
        libraryThePornDbCover = null
        libraryThePornDbLoading = false
    }

    private fun refreshMetaTubeConfiguration(alsoThePornDb: Boolean = false) {
        if (alsoThePornDb) invalidateThePornDbPresentation()
        AdultArtwork.clear()
        libraryMetaTubeMisses.clear()
        libraryNsfwFilter = LibraryNsfwFilter()
        library?.let { library = it.copy(metaTube = emptyMap()) }
        clearLibraryAdultArtwork()
        val access = playbackAccess() ?: return
        refreshLibraryAfterProviderChange(access)
        WorkspaceWidget.refresh(getApplication<Application>())
    }

    private fun invalidateThePornDbPresentation() {
        AdultArtwork.clear()
        libraryThePornDbMisses.clear()
        libraryNsfwFilter = LibraryNsfwFilter()
        library?.let { library = it.copy(thePornDb = emptyMap()) }
    }

    private fun refreshThePornDbConfiguration() {
        invalidateThePornDbPresentation()
        clearLibraryAdultArtwork()
        val access = playbackAccess() ?: return
        refreshLibraryAfterProviderChange(access)
        WorkspaceWidget.refresh(getApplication<Application>())
    }

    private fun refreshLibraryAfterProviderChange(access: PlaybackAccess) {
        viewModelScope.launch {
            showLibrary(access)
            if (page == Page.Library && access == playbackAccess()) {
                if (location.libraryFileId != null) {
                    selectLibrarySeason(librarySeason)
                    loadLibraryAdultArtwork()
                }
                fetchLibraryMetadata(access)
            }
        }
    }

    internal fun loadLibraryAdultArtwork() {
        clearLibraryAdultArtwork()
        val data = library ?: return
        val route = location
        val work = route.libraryFileId?.let(data::workContaining) ?: return
        val thePornDbPoster = data.thePornDbPoster(work)
        if (thePornDbPoster != null) {
            val app = getApplication<Application>()
            val access = playbackAccess() ?: return
            val privacyEpoch = app.appPrivacy?.accessEpoch
            val policy = libraryMetadataPolicyRevision
            fun current() = location === route && playbackAccess() == access &&
                app.appPrivacy?.accessEpoch == privacyEpoch && app.appPrivacy?.state?.value?.locked != true &&
                adultMetadataEnabled(app) && policy == libraryMetadataPolicyRevision &&
                ThePornDbConfigStore.revision.value == thePornDbPoster.configuration
            if (!current()) return
            libraryThePornDbLoading = true
            libraryAdultArtworkLookup = viewModelScope.launch {
                try {
                    val cover = AdultArtwork.load(app, thePornDbPoster)
                    if (current()) libraryThePornDbCover = cover
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The detail remains usable when the poster is unavailable.
                } finally {
                    if (currentCoroutineContext().isActive && current()) libraryThePornDbLoading = false
                }
            }
            return
        }
        val scope = libraryMetaTubeScope() ?: return
        val match = data.metaTubeMatch(work) ?: return
        libraryMetaTubeMatch = match
        libraryMetaTubeLoading = true
        libraryAdultArtworkLookup = viewModelScope.launch {
            try {
                val cover = AdultArtwork.load(getApplication<Application>(),
                    MetaTubePoster(scope.access.owner, match.movie, scope.configuration))
                if (libraryMetaTubeCurrent(scope)) libraryMetaTubeCover = cover
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A missing cover or an unavailable server leaves the existing detail usable.
            } finally {
                if (currentCoroutineContext().isActive && libraryMetaTubeCurrent(scope)) libraryMetaTubeLoading = false
            }
        }
    }

    internal data class LibraryTmdbScope(
        val access: PlaybackAccess,
        val route: WorkspaceLocation,
        val epoch: Int,
        val language: String,
        val privacyEpoch: Long?,
        val policyRevision: Int,
    )

    internal fun libraryTmdbScope(): LibraryTmdbScope? {
        val data = library?.takeIf { it.metadataPolicyRevision == libraryMetadataPolicyRevision } ?: return null
        val work = location.libraryFileId?.let(data::workContaining) ?: return null
        if (!work.metadata.allows(LibraryMetadataProvider.Tmdb)) return null
        val access = playbackAccess() ?: return null
        return LibraryTmdbScope(access, location, TmdbCatalog.revision.value, libraryLanguage(),
            getApplication<Application>().appPrivacy?.accessEpoch, libraryMetadataPolicyRevision).takeIf(::libraryTmdbCurrent)
    }

    internal fun libraryTmdbCurrent(scope: LibraryTmdbScope): Boolean {
        val privacy = getApplication<Application>().appPrivacy
        return scope.access == playbackAccess() && scope.route === location &&
            scope.epoch == TmdbCatalog.revision.value && scope.language == libraryLanguage() &&
            scope.policyRevision == libraryMetadataPolicyRevision && scope.privacyEpoch == privacy?.accessEpoch &&
            privacy?.state?.value?.locked != true
    }

    internal fun launchLibraryTmdb(scope: LibraryTmdbScope, action: suspend () -> Unit): Job? {
        if (!libraryTmdbCurrent(scope)) return null
        libraryTmdbAction?.cancel()
        return viewModelScope.launch { action() }.also { libraryTmdbAction = it }
    }

    internal suspend fun libraryTmdbToken(scope: LibraryTmdbScope): String {
        if (!libraryTmdbCurrent(scope)) throw CancellationException()
        return withContext(Dispatchers.IO) { tmdbCatalog.token() }?.takeIf { libraryTmdbCurrent(scope) }
            ?: if (!libraryTmdbCurrent(scope)) throw CancellationException() else throw TmdbFailure(401)
    }

    internal suspend fun <T> libraryTmdbDocument(scope: LibraryTmdbScope, key: String,
        fetch: suspend (String) -> JSONObject, parse: (JSONObject) -> T, onLoaded: (T) -> Unit = {}): T {
        if (!libraryTmdbCurrent(scope) || !tmdbCatalog.hasToken()) throw CancellationException()
        val stored = withVerifiedAccountData { owner -> tmdbCatalog.document(owner, scope.language, key, scope.epoch) }
        if (!libraryTmdbCurrent(scope)) throw CancellationException()
        val parsed = stored?.let { withContext(Dispatchers.Default) { runCatching { parse(it) }.getOrNull() } }
        if (parsed != null) {
            if (!libraryTmdbCurrent(scope)) throw CancellationException()
            onLoaded(parsed)
            if (withVerifiedAccountData { tmdbCatalog.documentFresh(it,scope.language,key) }) return parsed
        }
        val document = try { fetch(libraryTmdbToken(scope)) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { return parsed ?: throw failure }
        val result = withContext(Dispatchers.Default) { parse(document) }
        if (!libraryTmdbCurrent(scope)) throw CancellationException()
        onLoaded(result)
        try {
            writeLibraryTmdb(scope) { owner -> tmdbCatalog.saveDocument(owner, scope.language, key, document, scope.epoch) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A cache write failure must not discard metadata already fetched for this page.
        }
        return result
    }

    private suspend fun <T> writeLibraryTmdb(scope: LibraryTmdbScope, write: (String) -> T): T {
        if (!libraryTmdbCurrent(scope)) throw CancellationException()
        val operation = currentCoroutineContext()
        val privacy = getApplication<Application>().appPrivacy
        return withVerifiedAccountData { owner ->
            operation.ensureActive()
            if (owner != scope.access.owner || scope.privacyEpoch != privacy?.accessEpoch ||
                privacy?.state?.value?.locked == true || scope.epoch != TmdbCatalog.revision.value ||
                scope.policyRevision != libraryMetadataPolicyRevision) throw CancellationException()
            write(owner)
        }
    }

    internal suspend fun correctLibraryMatch(scope: LibraryTmdbScope, candidate: TmdbWork): Boolean {
        if (!libraryTmdbCurrent(scope)) return false
        val work = scope.route.libraryFileId?.let { library?.workContaining(it) } ?: return false
        val saved = writeLibraryTmdb(scope) { owner ->
            tmdbCatalog.bind(owner, scope.language, work.media.mapTo(mutableSetOf()) { it.file.id }, candidate, scope.epoch)
        }
        if (saved && libraryTmdbCurrent(scope)) {
            libraryDetailsLookup?.cancel()
            libraryRichTarget = null
            libraryRichDetails = null
            showLibrary(scope.access)
            selectLibrarySeason(librarySeason)
            loadLibraryAdultArtwork()
        }
        return saved
    }

    internal suspend fun chooseLibraryArtwork(scope: LibraryTmdbScope, identity: TmdbIdentity, choice: TmdbWorkArtwork) {
        val work = scope.route.libraryFileId?.let { library?.workContaining(it) } ?: return
        if (library?.tmdbIdentity(work) != identity) return
        val saved = writeLibraryTmdb(scope) { owner -> tmdbCatalog.artwork(owner, identity, choice, scope.epoch) }
        if (saved && libraryTmdbCurrent(scope)) showLibrary(scope.access)
    }

    private fun loadRichLibraryDetails(identity: TmdbIdentity) {
        val scope = libraryTmdbScope() ?: return
        val target = scope to identity
        if (target == libraryRichTarget || !tmdbCatalog.hasToken()) return
        libraryDetailsLookup?.cancel()
        libraryRichTarget = target
        val key = LibraryRichCacheKey(scope.access.owner, scope.language, scope.epoch, identity)
        val cached = libraryRichCache.get(key)?.takeIf { (saved, _) -> SystemClock.elapsedRealtime() - saved < 10 * 60_000 }
        libraryRichDetails = cached?.second
        if (cached != null) {
            libraryRichLoading = false
            return
        }
        libraryRichLoading = true
        libraryDetailsLookup = viewModelScope.launch {
            try {
                libraryTmdbDocument(scope, "work-${identity.key}",
                    fetch = { token -> tmdbClient.richDetails(token, identity, scope.language) },
                    parse = { TmdbDetails.from(identity, it) },
                    onLoaded = { result ->
                        if (libraryTmdbCurrent(scope) && libraryRichTarget === target) {
                            libraryRichCache.put(key, SystemClock.elapsedRealtime() to result)
                            libraryRichDetails = result
                            libraryRichLoading = false
                        }
                    })
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The base work and owned files remain available when richer metadata cannot load.
            } finally {
                if (libraryRichTarget === target) libraryRichLoading = false
            }
        }
    }

    private fun clearRichLibraryDetails() {
        libraryDetailsLookup?.cancel()
        libraryTmdbAction?.cancel()
        libraryRichTarget = null
        libraryRichDetails = null
        libraryRichLoading = false
    }

    internal fun refreshVisibleLibraryDetail(previous: LibraryPresentation?, current: LibraryPresentation) {
        val fileId = location.libraryFileId ?: return
        val work = current.workContaining(fileId) ?: return
        val oldTmdb = previous?.let { it.workContaining(fileId)?.let(it::tmdbIdentity) }
        val oldAdult = previous?.let { it.workContaining(fileId)?.let(it::adultMetadata) }
        if (oldTmdb != current.tmdbIdentity(work)) selectLibrarySeason(librarySeason)
        if (oldAdult != current.adultMetadata(work)) loadLibraryAdultArtwork()
    }

    fun openLibraryWork(fileId: String) {
        if (page != Page.Library || location.libraryFileId != null) return
        val access = playbackAccess() ?: return
        val data = library?.takeIf { it.owner == access.owner } ?: return
        val work = data.workContaining(fileId) ?: return
        navigate(location.copy(libraryFileId = fileId, parent = location))
        prepareLibraryWork(access, data, work)
    }

    private fun prepareLibraryWork(
        access: PlaybackAccess, data: LibraryPresentation, work: LibraryWork, preferredSeason: Int? = null,
    ) {
        val resume = data.resumeFor(work.media)?.fileId
        val recentSeason = work.seasons.firstOrNull { season ->
            season.slots.any { slot -> slot.versions.any { it.file.id == resume } }
        }?.number
        selectLibrarySeason(preferredSeason?.takeIf { season -> work.seasons.any { it.number == season } } ?: recentSeason)
        loadLibraryAdultArtwork()
        fetchLibraryMetadata(access)
    }

    internal fun restoreLibraryWindow(saved: LibraryRouteState): WorkspaceLocation? {
        val access = playbackAccess() ?: return null
        if (starting || !signedIn || saved.restoreId != access.stamp?.restoreId ||
            getApplication<DroidApplication>().appPrivacy.state.value.locked) return null
        // Android often recreates only the top activity. Its parent windows must reuse the
        // same route objects as they return to the foreground, or Back would reopen a child.
        val root = generateSequence(location) { it.parent }.firstOrNull {
            it.page == Page.Library && it.libraryFileId == null && it.libraryBrowse == null
        }
        if (root != null) {
            val restored = saved.applyTo(root)
            val existing = generateSequence(location) { it.parent }.firstOrNull { it == restored }
            if (existing != null) {
                if (existing === location && saved.season != null && librarySeason != saved.season) {
                    if (library != null) selectLibrarySeason(saved.season) else librarySeason = saved.season
                }
                return existing
            }
            if (location !== root) return null
        }
        if (root == null) open(Page.Library)
        val target = saved.applyTo(location)
        libraryBrowseSort = saved.sort
        libraryBrowseDescending = saved.descending
        navigate(target)
        val file = target.libraryFileId ?: return target
        val data = library
        if (data == null) {
            librarySeason = saved.season
            pendingHomeWork = target
            if (!loading) refresh()
        } else {
            val work = data.workContaining(file)
            if (work == null) {
                closeLibraryWindow(target)
                return null
            }
            prepareLibraryWork(access, data, work, saved.season)
        }
        return target
    }

    internal fun closeLibraryWindow(route: WorkspaceLocation) {
        if (location !== route) return
        val parent = route.parent ?: return
        navigate(parent)
        val file = parent.libraryFileId ?: return
        val data = library ?: return
        val access = playbackAccess() ?: return
        data.workContaining(file)?.let { prepareLibraryWork(access, data, it) }
    }

    fun openLibraryBrowse(browse: LibraryBrowsePage) {
        if (page != Page.Library || location.libraryFileId != null || location.libraryBrowse == browse ||
            playbackAccess() == null) return
        navigate(location.copy(libraryBrowse = browse, parent = location))
    }

    fun browseRelated(filter: LibraryNsfwFilter): WorkspaceLocation {
        val child = location.copy(libraryFileId = null, libraryBrowse = LibraryBrowsePage.Category(LibraryCategory.Nsfw),
            parent = location).apply { facets = filter }
        navigate(child)
        return child
    }

    fun applyLibraryNsfwOrganization(options: LibraryBrowsePresentation) {
        libraryNsfwOrganization = options
        options.save(prefs)
    }

    fun selectLibrarySeason(season: Int?) {
        val route = location
        val access = playbackAccess() ?: return
        val data = library?.takeIf { it.owner == access.owner } ?: return
        val work = route.libraryFileId?.let(data::workContaining) ?: return
        librarySeason = season
        libraryEpisodes = emptyMap()
        libraryEpisodeLookup?.cancel()
        val currentSeason = (season ?: work.seasons.firstOrNull()?.number)?.takeIf { it >= 0 }
        val identity = data.tmdbIdentity(work)?.takeIf { data.metadataPolicyRevision == libraryMetadataPolicyRevision } ?: run {
            libraryDetailsLookup?.cancel()
            libraryRichTarget = null
            libraryRichDetails = null
            libraryRichLoading = false
            return
        }
        if (skipsMetadata(access.owner, work)) {
            libraryDetailsLookup?.cancel()
            libraryRichTarget = null
            libraryRichDetails = null
            libraryRichLoading = false
            return
        }
        loadRichLibraryDetails(identity)
        if (!tmdbCatalog.hasToken()) return
        val cached = data.tmdbMatch(work)
        val epoch = TmdbCatalog.revision.value
        val language = libraryLanguage()
        val privacy = getApplication<Application>().appPrivacy
        val privacyEpoch = privacy?.accessEpoch
        val policyRevision = libraryMetadataPolicyRevision
        fun current() = route === location && access == playbackAccess() && epoch == TmdbCatalog.revision.value &&
            policyRevision == libraryMetadataPolicyRevision && language == libraryLanguage() &&
            privacy?.state?.value?.locked != true && privacy?.accessEpoch == privacyEpoch
        val seasonKey = currentSeason?.takeIf { identity.kind == TmdbKind.Tv }
            ?.let { LibraryTmdbSeason(access.owner, language, epoch, identity, it) }
        val storedEpisodes = seasonKey?.let { libraryTmdbSeasons.get(it) }
        if (storedEpisodes != null && current()) libraryEpisodes = storedEpisodes
        if (cached?.needsDetails == false && (seasonKey == null || storedEpisodes != null)) return
        libraryEpisodeLookup = viewModelScope.launch {
            val token = try {
                withContext(Dispatchers.IO) { tmdbCatalog.token() } ?: return@launch
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@launch
            }
            if (!current()) return@launch
            if (seasonKey != null && storedEpisodes == null) launch {
                try {
                    val episodes = tmdbClient.season(token, identity, seasonKey.season, language)
                    if (current()) {
                        libraryTmdbSeasons.put(seasonKey, episodes)
                        libraryEpisodes = episodes
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep the season and episode numbers derived from the owned files.
                }
            }
            if (cached?.needsDetails != false) {
                try {
                    val localized = tmdbClient.details(token, identity, language)
                    if (!current()) return@launch
                    if (localized != null) {
                        val operation = currentCoroutineContext()
                        if (withVerifiedAccountData { owner ->
                            operation.ensureActive()
                            owner == access.owner && policyRevision == libraryMetadataPolicyRevision && privacy?.accessEpoch == privacyEpoch &&
                                privacy?.state?.value?.locked != true && tmdbCatalog.refresh(owner, language, localized, epoch)
                        }) showLibrary(access)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Episode information and rich details load independently.
                }
            }
        }
    }

    suspend fun reloadLibraryMetadata() {
        clearRichLibraryDetails()
        libraryMetadataLookup?.cancel()
        libraryEpisodeLookup?.cancel()
        libraryTmdbMisses.clear()
        val access = playbackAccess() ?: return
        showLibrary(access)
        if (location.libraryFileId != null) selectLibrarySeason(librarySeason)
        fetchLibraryMetadata(access)
    }

    private fun matchOptions(owner: String) = getApplication<Application>().getSharedPreferences(
        "auto-match-" + com.snaix.pikpak.drive.preview.digestKey(owner), android.content.Context.MODE_PRIVATE)

    internal fun skipsMetadata(owner: String, work: LibraryWork): Boolean {
        val options = matchOptions(owner)
        return work.media.any { options.getBoolean(it.file.id, false) }
    }

    internal fun setSkipMetadata(work: LibraryWork, skip: Boolean) {
        val access = playbackAccess() ?: return
        if (library?.workContaining(location.libraryFileId ?: return) != work) return
        matchOptions(access.owner).edit().apply {
            for (item in work.media) if (skip) putBoolean(item.file.id, true) else remove(item.file.id)
        }.apply()
        libraryMetadataPolicyRevision++
        lastLibraryInputs = null
        libraryMetadataLookup?.cancel()
        libraryTmdbMisses.clear()
        libraryThePornDbMisses.clear()
        libraryMetaTubeMisses.clear()
        viewModelScope.launch {
            if (access == playbackAccess()) {
                showLibrary(access)
                if (!skip && access == playbackAccess()) fetchLibraryMetadata(access, batch = false)
            }
        }
    }

    private fun fetchLibraryMetadata(
        access: PlaybackAccess,
        batch: Boolean = location.libraryFileId == null,
        queue: LibraryCacheQueue.Session? = null,
    ): Job? {
        if (batch && getApplication<DroidApplication>().activeCloudModel === this && access.stamp != null) {
            val sources = library?.sources.orEmpty()
            if (sources.isNotEmpty() && libraryInputs(access, sources) != lastLibraryInputs) updateLibraryCache()
            return null
        }
        if (libraryCacheStatus.value.blocksAutomaticWork ||
            routeLibraryProgress?.phase == LibraryScanPhase.Files) return null
        if (!batch && libraryMetadataLookupIsBatch && libraryMetadataLookup?.isActive == true) return null
        libraryMetadataLookup?.cancel()
        libraryMatchLoading = false
        if (routeLibraryProgress?.phase?.isMetadata == true) routeLibraryProgress = null
        if (page != Page.Library) return null
        val initial = library?.takeIf {
            it.owner == access.owner && it.metadataPolicyRevision == libraryMetadataPolicyRevision
        } ?: return null
        val route = location
        val ownedQueue = if (batch) queue ?: cacheQueue.begin() else null
        libraryMatchLoading = !batch
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                matchLibraryMetadata(access, initial, route.takeUnless { batch }, ownedQueue) { routeLibraryProgress = it }
            } finally {
                ownedQueue?.finish()
                if (libraryMetadataLookup === currentCoroutineContext()[Job]) {
                    if (routeLibraryProgress?.phase?.isMetadata == true) routeLibraryProgress = null
                    libraryMatchLoading = false
                }
            }
        }
        libraryMetadataLookup = job
        libraryMetadataLookupIsBatch = batch
        job.start()
        return job
    }

    internal suspend fun readLibraryMovieDuration(
        access: PlaybackAccess,
        file: CloudFile,
        current: () -> Boolean,
    ): Double? {
        if (!current()) return null
        val info = try {
            withContext(AccountSessions.bind(access.stamp)) { io("info", "id" to file.id) as? JSONObject }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: CloudError) {
            null
        }
        if (!current() || info?.stringOrNull("id") != file.id) return null
        return ScreenFileDetails.from(info)?.durationSeconds
    }

    private data class LibraryPresentationScope(
        val access: PlaybackAccess,
        val language: String,
        val tmdbRevision: Int,
        val adultMetadata: Boolean,
        val metaTubeRevision: Int,
        val thePornDbRevision: Int,
        val matchRevision: Int,
        val policyRevision: Int,
        val privacyEpoch: Long?,
    )

    private fun libraryPresentationScope(access: PlaybackAccess): LibraryPresentationScope {
        val app = getApplication<Application>()
        return LibraryPresentationScope(access, libraryLanguage(), TmdbCatalog.revision.value, adultMetadataEnabled(app),
            MetaTubeConfigStore.revision.value, ThePornDbConfigStore.revision.value,
            libraryMatchRevision, libraryMetadataPolicyRevision, app.appPrivacy?.accessEpoch)
    }

    private var playbackRefresh: Job? = null
    private var progressRevision = 0L

    // Updating a timestamp must not reopen the database, reload all artwork or trigger matching.
    // The activity can resume before the remote history reporter has finished its cooldown.
    private fun refreshLibraryPlayback(access: PlaybackAccess) {
        progressRevision++
        playbackRefresh?.cancel()
        if (page != Page.Library || access != playbackAccess()) return
        val current = library ?: firstLibraryDetail ?: return
        if (current.owner != access.owner) return
        playbackRefresh = viewModelScope.launch {
            val refreshed = try {
                withVerifiedAccountData { owner ->
                    val queue = playbackQueues.read(owner)
                    val (history, finished) = watchHistory.shelf(owner, libraryWatchEvidence(
                        watchHistory.cached(access.stamp?.account?.coreOwner), watchHistory.localRecords(owner), queue))
                    if (current.history == history && current.finishedLocally == finished &&
                        current.currentQueueFile == queue?.current) return@withVerifiedAccountData null
                    current.copy(history = history, finishedLocally = finished, currentQueueFile = queue?.current).also {
                        it.contentRevision = current.contentRevision
                        it.shelves = current.shelves
                    }
                }
            } catch (_: TransferOwnerChanged) { return@launch } ?: return@launch
            if (access != playbackAccess() || page != Page.Library) return@launch
            if (library === current) library = refreshed
            else if (library == null && firstLibraryDetail === current) firstLibraryDetail = refreshed
        }
    }

    internal suspend fun showLibrary(access: PlaybackAccess, offscreen: Boolean = false): LibraryPresentation? {
        if (access != playbackAccess() || !offscreen && page != Page.Library) return null
        val scope = libraryPresentationScope(access)
        val progressAtRead = progressRevision
        val app = getApplication<Application>()
        val previews = libraryScanPreviews
        val incomplete = libraryIncompleteSources
        val term = libraryTerm
        val data = withVerifiedAccountData { owner ->
            val stored = libraryStore.read(owner)
            val saved = stored.copy(sources = stored.sources.map { source ->
                val preview = previews[source.folder.id]?.takeIf { it.revision == source.revision }
                    ?: return@map source
                val snapshot = preview.snapshot
                // Keep the last complete library while a cache pass is still discovering folders.
                source.copy(files = (source.files.orEmpty() + snapshot.files).associateBy(CloudFile::id).values.toList(),
                    folderParents = source.folderParents + snapshot.folderParents).withoutExcludedSubtrees()
            })
            val bindings = screenBindings.read(owner)
            val tmdb = tmdbCatalog.library(owner, scope.language)
            val works = libraryDb.grouping.resolve(owner, saved, bindings, tmdb.links)
            val queue = playbackQueues.read(owner)
            val (history, finishedLocally) = watchHistory.shelf(owner, libraryWatchEvidence(watchHistory.cached(access.stamp?.account?.coreOwner),
                watchHistory.localRecords(owner), queue))
            val fileIds = works.asSequence().flatMap { work -> work.media.asSequence().map { it.file.id } }
            val nsfw = metaTubeMatches.nsfwBindings(owner, fileIds)
            val showAdultMetadata = scope.adultMetadata && app.appPrivacy?.state?.value?.locked != true
            val thePornDb = thePornDbMatches.read(owner, fileIds, showAdultMetadata && thePornDbConfig.active)
            val metaTube = if (showAdultMetadata) {
                val endpoint = runCatching { metaTubeConfig.readActive()?.endpoint }.getOrNull()
                endpoint?.let { metaTubeMatches.library(owner, works.asSequence().filter { work ->
                    work.metaTubeEligible && work.metadata.allows(LibraryMetadataProvider.MetaTube)
                }.flatMap { work ->
                    work.media.asSequence().map { it.file.id }
                }, it) }.orEmpty()
            } else emptyMap()
            val missing = saved.sources.map { it.folder.id }.toSet().intersect(incomplete)
            LibraryPresentation(owner, saved.sources, works, saved.annotations, history, missing.isNotEmpty(),
                libraryCollections.read(owner), finishedLocally,
                tmdb = tmdb.works, tmdbLinks = tmdb.links, currentQueueFile = queue?.current, tmdbArtwork = tmdb.artwork,
                metaTube = metaTube, metaTubeConfiguration = scope.metaTubeRevision, tmdbManualFiles = tmdb.manualFiles,
                metadataPolicyRevision = scope.policyRevision, nsfwBindings = nsfw, incompleteSourceIds = missing,
                tmdbCheckedSeriesFiles = tmdb.checkedSeriesFiles, thePornDb = thePornDb.matches,
                thePornDbConfiguration = scope.thePornDbRevision, thePornDbNsfwBindings = thePornDb.nsfwBindings,
                categoryOverrides = screenBindings.categories(owner)).also {
                it.contentRevision = libraryDb.contentRevision.get()
                it.shelves = libraryDb.index(it, term, tmdbCatalog.credits(owner, scope.language))
            }
        }
        if (access == playbackAccess() && scope == libraryPresentationScope(access) &&
            previews === libraryScanPreviews && incomplete == libraryIncompleteSources) {
            if (page == Page.Library) {
                displayedLibraryScope = scope
                library = data
                if (progressRevision != progressAtRead) refreshLibraryPlayback(access)
                firstLibraryPage = null
                val requested = pendingHomeWork
                pendingHomeWork = null
                firstLibraryDetail = null
                if (requested != null && requested === location) {
                    val work = requested.libraryFileId?.let(data::workContaining)
                    if (work != null) prepareLibraryWork(access, data, work, librarySeason)
                    else {
                        closeLibraryWindow(requested)
                        notice = appString(R.string.library_unavailable)
                    }
                }
            }
            return data
        }
        return null
    }

    private suspend fun refreshLibrary(sourceId: String?, userInitiated: Boolean) {
        val access = playbackAccess() ?: return
        val app = getApplication<DroidApplication>()
        val requestedRoute = location
        val batch = requestedRoute.libraryFileId == null
        if (batch && app.activeCloudModel === this && access.stamp != null) {
            // Navigation owns only the snapshot read. The account service owns the queue and scan.
            if (library == null && requestedRoute.libraryBrowse == null) {
                val locale = homePageKey()
                val first = try {
                    withVerifiedAccountData { owner ->
                        if (libraryCollections.read(owner).selected == LibraryCollection.All)
                            LibraryHomePage.read(libraryDb, owner, locale) else null
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
                if (access == playbackAccess() && location === requestedRoute && library == null && locale == homePageKey()) firstLibraryPage = first
            }
            // A concurrent index or settings change can invalidate the first snapshot.
            val snapshot = showLibrary(access) ?: run {
                if (location !== requestedRoute || access != playbackAccess()) return
                showLibrary(access) ?: run {
                    if (location === requestedRoute && access == playbackAccess() && library == null)
                        loadError = appString(R.string.library_unavailable)
                    return
                }
            }
            // Display local cards first. Use the same account-scoped Core sync as Drive before
            // starting the scanner, so a cold launch does not match stale, already removed files.
            val epoch = app.appPrivacy.accessEpoch
            if (shouldCheckLibraryIndex(
                    home = requestedRoute.libraryBrowse == null && sourceId == null,
                    hasRoots = snapshot.sources.isNotEmpty(),
                    supported = api.supportsFolderIndex && api.supportsCachedDriveListing,
                    automatic = folderStatsEnabled, manual = userInitiated,
                    now = SystemClock.elapsedRealtime(), success = lastIndexSync, failure = lastIndexFailure?.at,
                ) && !app.appPrivacy.state.value.locked) {
                val generation = loadGeneration
                checkingLibraryIndex = true
                try {
                    synchronizeIndex().await()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    if (error is CloudError && error.code == "auth") throw error
                    // An unavailable index is not an empty library. Offline launches stay quiet.
                    if (userInitiated && access == playbackAccess()) notice = appString(R.string.library_index_unavailable)
                } finally {
                    if (generation == loadGeneration) checkingLibraryIndex = false
                }
            }
            currentCoroutineContext().ensureActive()
            if (access != playbackAccess() || location !== requestedRoute ||
                app.appPrivacy.state.value.locked || app.appPrivacy.accessEpoch != epoch) return
            if (userInitiated || snapshot.sources.isNotEmpty() &&
                libraryInputs(access, snapshot.sources) != lastLibraryInputs) updateLibraryCache(sourceId)
            return
        }
        if (batch || !libraryMetadataLookupIsBatch) libraryMetadataLookup?.cancel()
        val queue = if (batch && !libraryCacheStatus.value.blocksAutomaticWork) cacheQueue.begin() else null
        var matching: Job? = null
        try {
            showLibrary(access)
            if (queue != null) {
                scanLibrary(access, followedOnly = false, sourceId = sourceId, queue = queue)
                val previous = library
                showLibrary(access)?.let { refreshVisibleLibraryDetail(previous, it) }
            }
            if (!batch && location === requestedRoute) {
                clearRichLibraryDetails()
                selectLibrarySeason(librarySeason)
                loadLibraryAdultArtwork()
            }
            if (batch || location === requestedRoute) matching = fetchLibraryMetadata(access, batch, queue)
        } finally {
            if (matching == null) queue?.finish()
        }
    }

    private fun setLibraryCacheStatus(status: LibraryCacheStatus) {
        cacheLibraryProgress = status.progress
        mutableLibraryCacheStatus.value = status
    }

    internal fun updateLibraryCache(sourceId: String? = null, retryUnmatched: Boolean = false) {
        val app = getApplication<DroidApplication>()
        val stamp = playbackAccess()?.stamp ?: return
        if (libraryCacheStatus.value.blocksAutomaticWork || app.appPrivacy.state.value.locked) return
        val request = LibraryCacheRequest(UUID.randomUUID().toString(), stamp, sourceId)
        request.retryUnmatched = retryUnmatched
        libraryCacheRequest = request
        setLibraryCacheStatus(LibraryCacheStatus(running = true, progress = LibraryScanProgress(0)))
        try {
            LibraryCacheService.start(app, request.id)
        } catch (error: RuntimeException) {
            finishLibraryCache(request)
            throw error
        }
    }

    private var resumeChecked: AccountSession? = null

    internal fun resumeLibraryCache() {
        val app = getApplication<DroidApplication>()
        val stamp = playbackAccess()?.stamp ?: return
        if (resumeChecked == stamp || app.appPrivacy.state.value.locked || starting) return
        resumeChecked = stamp
        viewModelScope.launch {
            val run = try {
                withContext(Dispatchers.IO) { LibraryCheckpoint(libraryDb, stamp.account.dataScope).pending() }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null } ?: return@launch
            if (playbackAccess()?.stamp == stamp) updateLibraryCache(run.source)
        }
    }


    internal fun cancelLibraryCache(discard: Boolean = true) {
        val request = libraryCacheRequest ?: return
        if (discard) request.discardOnStop = true
        if (!discard) resumeChecked = null
        LibraryCacheService.stop(getApplication())
        libraryCacheRun?.cancel()
        if (libraryCacheRun == null) finishLibraryCache(request)
    }

    internal fun currentLibraryCacheRequest(id: String?): LibraryCacheRequest? = libraryCacheRequest?.takeIf {
        it.id == id && it.stamp == playbackAccess()?.stamp && libraryCacheStatus.value.running &&
            getApplication<Application>().appPrivacy?.state?.value?.locked != true
    }

    internal fun finishLibraryCache(request: LibraryCacheRequest, message: Int = R.string.model_cache_stopped, summary: String? = null) {
        if (libraryCacheRequest !== request) return
        libraryCacheRequest = null
        setLibraryCacheStatus(LibraryCacheStatus(message = summary ?: appString(message)))
    }

    internal suspend fun runLibraryCacheUpdate(request: LibraryCacheRequest) {
        val access = playbackAccess()?.takeIf {
            it.stamp == request.stamp && currentLibraryCacheRequest(request.id) === request
        }
        if (access == null) {
            finishLibraryCache(request)
            return
        }
        val job = checkNotNull(currentCoroutineContext()[Job])
        libraryCacheRun = job
        var message = R.string.model_cache_stopped
        var summary: String? = null
        try {
            val lookup = libraryMetadataLookup
            lookup?.cancel()
            lookup?.join()
            libraryTmdbMisses.clear()
            libraryMetaTubeMisses.clear()
            libraryThePornDbMisses.clear()
            val resume = withVerifiedAccountData { owner ->
                val journal = LibraryCheckpoint(libraryDb, owner)
                val run = journal.begin(request.id, request.sourceId)
                request.checkpoint = run
                LibraryResume(journal, run, journal.completed(run),
                    if (request.retryUnmatched) emptySet() else journal.recentMisses())
            }
            var sourceId = resume.run.source
            while (currentLibraryCacheRequest(request.id) === request) {
                val inputs = libraryInputs(access, withVerifiedAccountData(libraryStore::read).sources)
                val queue = cacheQueue.begin()
                try {
                    scanLibrary(access, followedOnly = false, sourceId = sourceId, cacheRequest = request, queue = queue)
                    if (currentLibraryCacheRequest(request.id) !== request) return
                    val previous = library
                    val snapshot = showLibrary(access, offscreen = true)
                    if (currentLibraryCacheRequest(request.id) !== request) return
                    if (snapshot != null) refreshVisibleLibraryDetail(previous, snapshot)
                    summary = null
                    if (snapshot == null || snapshot.sources.isEmpty()) {
                        message = if (snapshot == null) R.string.model_cache_retry else R.string.library_metadata_folders_empty
                    } else {
                        val complete = matchLibraryMetadata(access, snapshot, route = null, queue = queue, resume = resume,
                            onProgress = { reportLibraryCacheProgress(request, it) })
                        val deferred = queue.count(LibraryCacheOutcome.Unavailable)
                        message = when {
                            snapshot.incomplete -> R.string.library_cache_directory_incomplete
                            !complete && deferred == 0 -> R.string.model_cache_retry
                            else -> R.string.library_cache_ready
                        }
                        if (message == R.string.library_cache_ready && deferred > 0)
                            summary = appString(R.string.library_metadata_deferred, deferred)
                    }
                } finally {
                    queue.finish()
                }
                if (currentLibraryCacheRequest(request.id) !== request) return
                if (message == R.string.library_cache_ready) {
                    withContext(Dispatchers.IO + AccountSessions.bind(access.stamp)) {
                        try { listingCache.compactLegacy(access.owner,api) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: CloudError) { /* Retry optional compaction on the next sync. */ }
                        catch (_: org.json.JSONException) { }
                    }
                }
                // Coalesce real changes made during the run, including source edits and index commits.
                if (inputs == libraryInputs(access, withVerifiedAccountData(libraryStore::read).sources)) {
                    withContext(Dispatchers.IO) { resume.journal.finish(resume.run) }
                    lastLibraryInputs = inputs
                    break
                }
                sourceId = null
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (error is CloudError && error.code == "auth" && isCurrentAccount(request.stamp)) {
                expireSession(error.message)
            }
            message = R.string.model_cache_retry
        } finally {
            if (request.discardOnStop) request.checkpoint?.let { run ->
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { LibraryCheckpoint(libraryDb, access.owner).finish(run) }
                }
            }
            if (libraryCacheRun === job) {
                libraryCacheRun = null
                finishLibraryCache(request, message, summary.takeIf { message == R.string.library_cache_ready })
            }
        }
    }

    private fun reportLibraryCacheProgress(request: LibraryCacheRequest, progress: LibraryScanProgress) {
        if (currentLibraryCacheRequest(request.id) === request) {
            setLibraryCacheStatus(libraryCacheStatus.value.copy(progress = progress))
        }
    }

    internal suspend fun clearLibraryMetadataCache(stamp: AccountSession): Boolean {
        val app = getApplication<DroidApplication>()
        if (libraryCacheStatus.value.blocksAutomaticWork || app.appPrivacy.state.value.locked ||
            !app.accounts.isCurrent(stamp)) return false
        lastLibraryInputs = null
        libraryCacheClearingSession = stamp
        cacheQueue.clear()
        setLibraryCacheStatus(LibraryCacheStatus(clearing = true))
        try {
            val lookup = libraryMetadataLookup
            lookup?.cancel()
            lookup?.join()
            libraryScan.lock()
            try {
                withContext(Dispatchers.IO) {
                    app.accounts.access(stamp) {
                        if (app.appPrivacy.state.value.locked) throw TransferOwnerChanged()
                        val owner = stamp.account.dataScope
                        libraryDb.clear("sync", owner)
                        libraryStore.clearSnapshots(owner)
                        tmdbCatalog.clearCache(owner)
                        metaTubeMatches.clearCache(owner)
                        thePornDbMatches.clearCache(owner)
                        LibraryArtworkStore(app, owner).clear()
                    }
                }
                libraryMetadataPolicyRevision++
                libraryScanPreviews = emptyMap()
                libraryIncompleteSources = emptySet()
            } finally {
                libraryScan.unlock()
            }
            if (app.accounts.isCurrent(stamp)) {
                playbackAccess()?.let { showLibrary(it) }
                WorkspaceWidget.refresh(app)
            }
            return true
        } finally {
            if (libraryCacheClearingSession == stamp && libraryCacheStatus.value.clearing) {
                libraryCacheClearingSession = null
                setLibraryCacheStatus(LibraryCacheStatus())
            }
        }
    }

    internal suspend fun refreshLibraryAfterIndexCommit() {
        lastIndexSync = SystemClock.elapsedRealtime()
        lastIndexFailure = null
        coverRevision++
        lastLibraryInputs = null
        if (libraryCacheStatus.value.blocksAutomaticWork) return
        val access = playbackAccess() ?: return
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        while (page == Page.Library && access == playbackAccess() && privacy?.accessEpoch == epoch &&
            privacy?.state?.value?.locked != true) {
            val running = loadJob?.takeIf(Job::isActive) ?: libraryMetadataLookup?.takeIf(Job::isActive)
            if (running == null) {
                refresh()
                return
            }
            // A new cache is ready. Wait for the current scan to commit before reading it.
            running.join()
        }
    }

    internal suspend fun scanFollowedLibrary(owner: String) {
        val access = playbackAccess()?.takeIf { it.owner == owner } ?: return
        scanLibrary(access, followedOnly = true)
        showLibrary(access)
    }

    private suspend fun scanLibrary(access: PlaybackAccess, followedOnly: Boolean, sourceId: String? = null,
                                    cacheRequest: LibraryCacheRequest? = null, queue: LibraryCacheQueue.Session? = null) {
        libraryScan.lock()
        try {
            val privacy = getApplication<Application>().appPrivacy
            val privacyEpoch = privacy?.accessEpoch
            fun current(): Boolean {
                val allowed = if (cacheRequest != null) libraryCacheRequest === cacheRequest
                    else followedOnly || !libraryCacheStatus.value.blocksAutomaticWork
                return allowed && access == playbackAccess() && privacy?.state?.value?.locked != true &&
                    privacy?.accessEpoch == privacyEpoch
            }
            fun progress(value: LibraryScanProgress) {
                if (cacheRequest != null) reportLibraryCacheProgress(cacheRequest, value) else routeLibraryProgress = value
            }
            if (!current()) return
            val sources = withVerifiedAccountData(libraryStore::read).sources.filter {
                (!followedOnly || it.follow) && (sourceId == null || it.folder.id == sourceId)
            }
            if (sources.isEmpty()) return
            fun sourceKey(source: LibrarySource) = "directory:${source.folder.id}"
            queue?.enqueue(sources.map { sourceKey(it) to it.folder.name },
                sources.filter { it.metadata.isAdultOnly }.mapTo(mutableSetOf(), ::sourceKey))
            if (!followedOnly) {
                libraryScanPreviews = libraryScanPreviews - sources.map { it.folder.id }.toSet()
                progress(LibraryScanProgress(0))
            }
            val fresh = linkedMapOf<String, LibrarySnapshot>()
            var walkedFiles = 0
            var walkedVideos = 0
            for ((index, source) in sources.withIndex()) {
                if (!current()) return
                val id = source.folder.id
                queue?.running(sourceKey(source))
                val knownFiles = source.files.orEmpty().associateBy(CloudFile::id)
                var inspected = 0
                var changed = false
                val native = withContext(Dispatchers.IO + AccountSessions.bind(access.stamp)) {
                    try { api.nativeLibraryTree(access.owner,source,listingCache) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: CloudError) { null }
                    catch (_: org.json.JSONException) { null }
                }
                val result = native ?: scanLibraryFileTree(source.folder, source.excludedFolderIds, readCached = { parent ->
                    if (!current()) throw CancellationException()
                    readCachedFileTreeFolder(access, parent).also { listingCache.trackLibraryFolder(access.owner, parent, it) }
                }, onUpdate = if (followedOnly) null else { update ->
                    if (!current()) throw CancellationException()
                    progress(LibraryScanProgress(
                        walkedFiles + update.files,
                        update.totalFiles?.takeIf { index == sources.lastIndex && fresh.size == index }?.plus(walkedFiles),
                        walkedVideos + update.snapshot.files.size,
                    ))
                    // A partial prefix of an unchanged directory is not a new library.
                    val files = update.snapshot.files
                    for (i in inspected until files.size) {
                        val file = files[i]
                        val known = knownFiles[file.id]
                        if (known == null || metadataFileIdentity(known) != metadataFileIdentity(file)) changed = true
                    }
                    inspected = files.size
                    if (page == Page.Library && changed && libraryScanPreviews[id]?.snapshot != update.snapshot) {
                        changed = false
                        libraryScanPreviews = libraryScanPreviews + (id to LibraryScanPreview(source.revision, update.snapshot))
                        showLibrary(access)
                    }
                })
                if (native != null && !followedOnly) progress(LibraryScanProgress(
                    walkedFiles + result.files,
                    (walkedFiles + result.files).takeIf { index == sources.lastIndex && fresh.size == index },
                    walkedVideos + result.snapshot.files.size,
                ))
                walkedFiles += result.files
                walkedVideos += result.snapshot.files.size
                if (result.complete) fresh[id] = result.snapshot
                else queue?.complete(sourceKey(source), LibraryCacheOutcome.Unavailable)
            }
            if (!current()) return
            if (!followedOnly) {
                val attempted = sources.map { it.folder.id }.toSet()
                val others = if (sourceId == null) emptySet() else libraryIncompleteSources - attempted
                libraryIncompleteSources = others + (attempted - fresh.keys)
            }
            if (fresh.isEmpty()) return
            val completeSources = sources.filter { it.folder.id in fresh }
            if (completeSources.any { source ->
                val snapshot = fresh.getValue(source.folder.id)
                source.folderParents != snapshot.folderParents || source.files?.map(::metadataFileIdentity) !=
                    snapshot.files.map(::metadataFileIdentity)
            }) libraryMetadataPolicyRevision++
            val coroutine = currentCoroutineContext()
            val pending = withVerifiedAccountData { owner ->
                coroutine.ensureActive()
                if (privacy?.state?.value?.locked == true || privacy?.accessEpoch != privacyEpoch ||
                    !accounts.isCurrent(access.stamp)) emptyList()
                else libraryStore.apply(owner, completeSources, fresh)
            }
            if (current()) for (source in completeSources) queue?.complete(sourceKey(source), LibraryCacheOutcome.Cached)
            if (!followedOnly && current()) libraryScanPreviews = libraryScanPreviews - fresh.keys
            if (!current() || pending.isEmpty()) return
            val latest = withVerifiedAccountData(libraryStore::read).sources.associateBy { it.folder.id }
            for (notice in pending) {
                val source = latest[notice.source]
                if (current() && source?.follow == true && source.revision == notice.revision) {
                    LibraryFollowJob.post(getApplication(), access.owner, notice)
                }
            }
        } finally {
            if (!followedOnly && cacheRequest == null && routeLibraryProgress?.phase == LibraryScanPhase.Files) routeLibraryProgress = null
            libraryScan.unlock()
        }
    }

    private fun metadataFileIdentity(file: CloudFile) = Triple(file.id, file.parentId, file.name)

    fun readScreenCatalog(file: CloudFile, access: PlaybackAccess, complete: (ScreenCatalog) -> Unit) {
        if (access != playbackAccess()) return
        val visible = displayedDirectory?.takeIf { it.owner == access.owner && !it.favorites }
        val parent = file.parentId ?: visible?.parent?.takeIf {
            page == Page.Files && location.search == null && folder.id == it
        }
        val current = file.copy(parentId = parent)
        val listing = entries.takeIf { page == Page.Files && location.search == null && visible != null && visible.parent == parent }
        work(appString(R.string.screen_catalog), action = {
            val overrides = withVerifiedAccountData(screenBindings::read)
            withContext(Dispatchers.Default) {
                val siblings = listing ?: parent?.let { readSavedDriveDirectory(access.owner, it) }.orEmpty()
                ScreenCatalog(listOf(current) + siblings.map { it.copy(parentId = it.parentId ?: parent) }, overrides)
            }
        }) { if (access == playbackAccess()) complete(it) }
    }

    fun changeLibraryCategory(access: PlaybackAccess, identity: TmdbIdentity, category: LibraryCategory?) {
        if (access != playbackAccess()) return
        work(appString(R.string.library_change_category), {
            withVerifiedAccountData { screenBindings.setCategory(it, identity.key, category) }
            showLibrary(access)
        }) {}
    }

    fun saveScreenChanges(access: PlaybackAccess, edits: Map<String, ScreenChange>, complete: () -> Unit) {
        if (access != playbackAccess()) return
        libraryMetadataLookup?.cancel()
        libraryEpisodeLookup?.cancel()
        work(appString(R.string.screen_catalog), action = {
            withVerifiedAccountData { owner ->
                screenBindings.update(owner, edits).also { if (it) tmdbCatalog.removeAutomatic(owner, edits.keys) }
            }
        }) { accepted ->
            if (access != playbackAccess()) return@work
            notice = appString(if (accepted) R.string.screen_saved else R.string.screen_changed)
            if (accepted && page == Page.Library) viewModelScope.launch {
                clearRichLibraryDetails()
                showLibrary(access)
                if (location.libraryFileId != null) selectLibrarySeason(librarySeason)
                fetchLibraryMetadata(access)
            }
            complete()
        }
    }

    fun readScreenFileDetails(access: PlaybackAccess, file: CloudFile, complete: (ScreenFileDetails?) -> Unit) {
        if (access != playbackAccess()) return
        work(appString(R.string.ui_loading_details), action = {
            val response = readWithRetry("info", "id" to file.id) as? JSONObject
            response?.takeIf { it.stringOrNull("id")?.let { id -> id == file.id } != false }
                ?.let(ScreenFileDetails::from)
        }) { if (access == playbackAccess()) complete(it) }
    }

    fun lookupLibraryFormat(target: LibraryFormatTarget) {
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        fun current() = target.route === location && target.access == playbackAccess() &&
            privacy?.state?.value?.locked != true && epoch == privacy?.accessEpoch
        if (!current() || libraryFormatTarget == target) return
        libraryFormatLookup?.cancel()
        libraryFormatTarget = target
        libraryFormatLookup = viewModelScope.launch(AccountSessions.bind(target.access.stamp)) {
            val info = try {
                io("info", "id" to target.fileId) as? JSONObject
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }?.takeIf { it.stringOrNull("id") == target.fileId &&
                it.stringOrNull("kind")?.endsWith("folder", ignoreCase = true) != true }
            if (libraryFormatTarget == target && current() && info != null) {
                val key = OriginalMediaKey.of(target.access.owner, target.fileId, playbackFileVersion(info))
                libraryFormat = LibraryFormatResult(target, LibraryFileFormat(target.fileId, ScreenFileDetails.from(info), key))
            }
        }
    }

    private fun clearLibraryFormat() {
        libraryFormatLookup?.cancel()
        libraryFormatLookup = null
        libraryFormatTarget = null
        libraryFormat = null
    }

    fun playbackQueueSession(): PlaybackQueueSession? = playbackAccess()?.let { access ->
        val transfer = transferSession()
        PlaybackQueueSession(access, playbackQueues, ::playbackAccess,
            yieldDownloads = transfer?.let { session -> { enabled -> setPlaybackTransferYield(session, enabled) } },
            refresh = { id, owner, deviceScope ->
                withContext(AccountSessions.bind(access.stamp)) {
                    when {
                        owner != null -> readWithRetry("links", "id" to id, "owner" to owner) as JSONObject
                        deviceScope != null -> withContext(Dispatchers.IO) {
                            api.deviceScopedPlaybackLinks(transferHistory, deviceScope, id)
                        }
                        else -> readWithRetry("links", "id" to id) as JSONObject
                    }
                }
            }) { expected, entry -> resolveQueueEpisode(expected, entry) }
    }

    private suspend fun refreshSavedQueue() {
        val access = playbackAccess() ?: return
        val saved = withContext(Dispatchers.IO) { playbackQueues.read(access.owner) }
        if (playbackAccess() == access) savedVideoQueue = saved
    }

    fun clearPlaybackCache(file: CloudFile) {
        val disk = playbackDisk
        work(appString(R.string.stream_cache_clear), action = {
            withVerifiedAccountData { owner -> disk.clear(owner, file.id) }
        }) { cleared ->
            notice = appString(if (cleared) R.string.stream_cache_cleared else R.string.stream_cache_busy)
        }
    }

    fun readVideoQueue(complete: (VideoQueue) -> Unit) {
        val access = playbackAccess() ?: return
        work(appString(R.string.queue_title), action = {
            withVerifiedAccountData { owner -> playbackQueues.read(owner) }
        }) { queue ->
            if (playbackAccess() == access) {
                savedVideoQueue = queue
                if (queue == null) notice = appString(R.string.drive_queue_empty) else complete(queue)
            }
        }
    }

    fun addVideoToQueue(file: CloudFile) {
        val access = playbackAccess() ?: return
        val parent = playbackParentHint(file)
        work(appString(R.string.queue_title), action = {
            withVerifiedAccountData { owner ->
                val video = QueueVideo.from(file, parent)
                val current = playbackQueues.read(owner)
                var duplicate = false
                val updated = if (current == null) playbackQueues.replace(owner, VideoQueue(listOf(video), video.id))
                else playbackQueues.edit(owner, current.id) { queue ->
                    duplicate = queue.videos.any { it.id == video.id }
                    if (duplicate) queue else queue.copy(videos = queue.videos + video)
                }
                updated to duplicate
            }
        }) { (queue, duplicate) ->
            if (playbackAccess() == access) {
                savedVideoQueue = queue
                notice = appString(when {
                    queue == null -> R.string.queue_save_failed
                    duplicate -> R.string.queue_already_added
                    else -> R.string.queue_added
                })
            }
        }
    }

    private fun playbackParentHint(file: CloudFile): String? =
        file.parentId ?: folder.id.takeIf { page == Page.Files && location.search == null }

    fun openVideo(
        host: LifecycleOwner,
        file: CloudFile,
        resume: VideoQueue? = null,
        libraryResume: WatchRecord? = null,
        retry: ((String) -> Unit)? = null,
        restart: Boolean = false,
        complete: (EpisodeMedia, VideoQueue?) -> Unit,
    ) {
        val access = playbackAccess()
        if (access == null) {
            playbackLinks(host, file, retry) { links, start -> complete(EpisodeMedia(QueueVideo.from(file), links, start, emptyList(), emptyList()), null) }
            return
        }
        val fromHistory = page == Page.WatchHistory && resume == null && libraryResume == null
        val initial = QueueVideo.from(file, playbackParentHint(file))
        opening(host, retry = retry, action = {
            val candidates = if (resume?.ended == true) resume.around(1).ifEmpty { listOf(resume.currentVideo) }
                else if (resume != null) listOf(resume.currentVideo) + resume.around(1)
                else listOf(initial)
            // Overlap requests only for the video actually chosen in this account's library.
            // Never request a stream speculatively for the next item in a queue.
            val selected = resume == null && page == Page.Library && file.category == FileCategory.Video &&
                (library ?: firstLibraryDetail)?.takeIf { it.owner == access.owner }?.workContaining(file.id) != null
            var found: EpisodeMedia? = null
            for (candidate in candidates) {
                found = resolveQueueEpisode(access, candidate, fromHistory, libraryResume, selected)
                if (found != null) break
            }
            val episode = found ?: error(appString(R.string.queue_no_available))
            val position = if (restart) 0L else resume?.takeIf { it.current == episode.video.id && !it.ended && it.position > 0 }?.position
            val prepared = if (position == null) episode else episode.copy(start = episode.start.copy(position = position))
            val saved = withVerifiedAccountData { owner ->
                val previous = playbackQueues.read(owner)
                if (resume != null) {
                    playbackQueues.edit(owner, resume.id) { queue ->
                        if (queue.videos.none { it.id == episode.video.id }) queue
                        else queue.playing(episode.video, prepared.start.position)
                    }?.takeIf { it.current == episode.video.id }
                } else if (previous != null && previous.videos.any { it.id == episode.video.id }) {
                    playbackQueues.edit(owner, previous.id) { it.playing(episode.video, prepared.start.position) }
                } else {
                    val siblings = orderQueueVideos(prepared.directory, episode.video.parent)
                    val videos = if (siblings.any { it.id == episode.video.id }) siblings else listOf(episode.video)
                    playbackQueues.replace(owner, VideoQueue(videos, episode.video.id, previous?.autoplay ?: false,
                        prepared.start.position))
                }
            }
            prepared to saved
        }) { (prepared, queue) -> complete(prepared, queue) }
    }

    suspend fun resolveRestoredMedia(access: PlaybackAccess, video: QueueVideo, audio: Boolean): EpisodeMedia? {
        if (access != playbackAccess() || getApplication<DroidApplication>().appPrivacy.state.value.locked) return null
        if (!audio) return resolveQueueEpisode(access, video)
        val (links, start) = withContext(AccountSessions.bind(access.stamp)) {
            resolvePlaybackStart(video.file(), fromHistory = false)
        }
        return EpisodeMedia(video, links, start, emptyList(), emptyList()).takeIf { playbackAccess() == access }
    }

    private suspend fun currentVideoInfo(video: QueueVideo): JSONObject? {
        val info = try {
            readWithRetry("info", "id" to video.id) as? JSONObject
                ?: error(appString(R.string.ui_loading_details))
        } catch (error: CloudError) {
            val parent = video.parent ?: throw error
            if (error.code !in setOf("request", "not_found")) throw error
            val siblings = readWithRetry("files", "parent" to parent) as? JSONArray ?: throw error
            if (siblings.files().none { it.id == video.id }) return null
            throw error
        }
        if (info.stringOrNull("id")?.let { it != video.id } == true) return null
        if (info.stringOrNull("kind")?.endsWith("folder", ignoreCase = true) == true ||
            CloudFile(video.id, info.getString("name"), false).category != FileCategory.Video) return null
        return info
    }

    suspend fun resolveQueueEpisode(access: PlaybackAccess, video: QueueVideo, fromHistory: Boolean = false,
                                    libraryResume: WatchRecord? = null, selectedInLibrary: Boolean = false): EpisodeMedia? {
        if (playbackAccess() != access) throw CancellationException()
        var pendingLookup: String? = null
        try {
            val episode = withContext(AccountSessions.bind(access.stamp)) {
                supervisorScope {
                    suspend fun start(file: CloudFile) = resolvePlaybackStart(file, fromHistory, libraryResume)
                        .also { pendingLookup = it.second.lookupTicket }

                    // Stream and watch requests use only the stable file ID. Validate fresh
                    // metadata before accepting their result, even if the stream arrived first.
                    val early = if (selectedInLibrary) async { start(video.file()) } else null
                    val info = currentVideoInfo(video)
                    if (info == null) {
                        early?.cancel()
                        return@supervisorScope null
                    }
                    val name = info.getString("name")
                    val parent = if (!info.isNull("parent_id")) info.getString("parent_id") else video.parent
                    val current = QueueVideo(video.id, name, parent)
                    // Only the subtitle browser needs the entire ancestor path.
                    val path = currentFolderRoute()?.folders?.takeIf { it.lastOrNull()?.id == parent }.orEmpty()
                    val siblings = async {
                        if (parent == null) emptyList() else try {
                            (readWithRetry("files", "parent" to parent) as? JSONArray).files()
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { emptyList() }
                    }
                    val (links, watch) = early?.await() ?: start(current.file())
                    if (PlaybackSource.from(links).isEmpty()) {
                        if (links.optJSONArray("play").objects().any { it.optString("reason").contains("quota", ignoreCase = true) }) {
                            error(appString(R.string.ui_play_quota_required))
                        }
                        siblings.cancel()
                        return@supervisorScope null
                    }
                    val directory = siblings.await()
                    val stem = name.substringBeforeLast('.')
                    val captions = directory.filter { !it.folder && subtitleMime(it.name) != null &&
                        it.name.startsWith("$stem.", ignoreCase = true) }
                    val duration = links.attachPlaybackDurations(info) ?: watch.durationMs
                    EpisodeMedia(current, links, watch.copy(durationMs = duration), captions, path, directory, playbackFileVersion(info))
                }
            }
            if (playbackAccess() != access) throw CancellationException()
            if (episode != null) pendingLookup = null // handed to the player
            return episode
        } finally {
            WatchLookups.discard(pendingLookup)
        }
    }

    fun open(destination: Page) {
        val target = when {
            destination == Page.Files -> driveWorkspaces.activeTab()?.let(::workspaceLocation) ?: home
            destination == Page.Library && startupPage == Page.Library -> libraryHome
            destination.isDrawerDestination -> WorkspaceLocation(destination, parent = home)
            else -> WorkspaceLocation(destination, parent = location)
        }
        if (target == location) return
        navigate(target)
        if (destination == Page.Files) verifyWorkspaceRoute()
    }

    fun selectTaskTab(tab: TaskTab) {
        if (taskTab == tab) return
        taskTab = tab
        if (page == Page.Tasks) refresh()
    }

    fun openCloudTasks() {
        taskTab = TaskTab.Cloud
        if (page == Page.Tasks) refresh() else open(Page.Tasks)
    }

    fun openDrawerFavoriteFolder(file: CloudFile) {
        if (!signedIn || signingOut || favoritesOwner != transferHistory.verifiedAccountScope()) return
        val folder = drawerFavorites.firstOrNull { it.folder && it.id == file.id } ?: return
        val favorites = WorkspaceLocation(Page.Favorites, parent = home)
        navigate(WorkspaceLocation(Page.Files, folder = Folder(folder.id, folder.name), parent = favorites))
    }

    fun openFolder(file: CloudFile) {
        if (location.search != null) {
            locateDriveItem(file, openFolder = true)
            return
        }
        val folder = Folder(file.id, file.name)
        val target = if (page == Page.SharedFiles) {
            location.copy(folder = folder, parent = location)
        } else {
            WorkspaceLocation(Page.Files, folder = folder, parent = location)
        }
        navigate(target)
    }

    fun showInFolder(file: CloudFile) = locateDriveItem(file, openFolder = false)

    private fun locateDriveItem(file: CloudFile, openFolder: Boolean) {
        val origin = location
        val term = query
        val scope = origin.search?.scope
        val knownParent = when {
            scope == DriveSearchScope.CurrentFolder -> origin.parent
            origin.page == Page.Files && origin.search == null -> origin
            else -> null
        }?.takeIf { it.drivePath.isNotEmpty() }
        fun arrived(parent: WorkspaceLocation, name: String) {
            if (location !== origin || query != term || origin.search?.scope != scope) return
            val target = if (openFolder) WorkspaceLocation(Page.Files, Folder(file.id, name), parent = parent) else parent
            if (target !== origin) navigate(target.copy(returnTo = origin))
            else clearSelection()
            if (!openFolder) fileReveal = FileReveal(file.id)
        }
        if (knownParent != null) {
            arrived(knownParent, file.name)
            return
        }
        val owner = transferHistory.verifiedAccountScope()
        work(appString(R.string.search_locating_folder), action = {
            val chain = mutableListOf<Folder>()
            var itemName = file.name
            try {
                // A cached search result can outlive a rename or a move. Resolve the selected item first.
                visitDrivePath(file.id, checkpoint = {
                    if (location !== origin || query != term || origin.search?.scope != scope) throw CancellationException()
                }) { id, info ->
                    val name = info.getString("name")
                    if (id == file.id) itemName = name else chain += Folder(id, name)
                }
                chain.reverse()
            } catch (error: CloudError) {
                if (owner == null || error.code !in setOf("connect", "network", "timeout", "unavailable")) throw error
                val cached = withContext(Dispatchers.IO) { listingCache.cachedParentPath(owner, file, { readSavedDriveDirectory(owner,it) }) { ensureActive() } }
                    ?: throw error
                chain.clear()
                chain.addAll(cached)
            }
            val parent = chain.fold(home) { route, folder -> WorkspaceLocation(Page.Files, folder, parent = route) }
            parent to itemName
        }) { (parent, name) -> arrived(parent, name) }
    }

    private suspend fun visitDrivePath(
        itemId: String,
        rootId: String = "",
        checkpoint: () -> Unit,
        visit: (String, JSONObject) -> Unit,
    ) {
        val visited = mutableSetOf<String>()
        var id = itemId
        while (id != rootId) {
            checkpoint()
            check(id.isNotEmpty() && id != "*" && visited.add(id)) { appString(R.string.search_path_unavailable) }
            val info = readWithRetry("info", "id" to id) as JSONObject
            visit(id, info)
            // Older cores can omit parent_id. Confirm that the item really belongs to the drive root.
            if (info.isNull("parent_id")) {
                check(rootId.isEmpty() && readWithRetry("files", "parent" to "").files().any { it.id == id }) {
                    appString(R.string.search_path_unavailable)
                }
                return
            }
            id = info.getString("parent_id")
        }
    }

    fun currentFolderRoute(): FolderRoute? =
        location.drivePath.mapNotNull(WorkspaceLocation::folder).takeIf(List<Folder>::isNotEmpty)?.let(::FolderRoute)

    private fun currentWorkspaceTab(): DriveWorkspaceTab? =
        driveWorkspaces.activeTab()?.takeIf { it.id == location.workspaceTabId && location.search == null }

    private fun workspaceLocation(tab: DriveWorkspaceTab): WorkspaceLocation =
        tab.route.folders.fold(home) { parent, folder -> WorkspaceLocation(Page.Files, folder, parent = parent) }
            .copy(workspaceTabId = tab.id)

    private fun saveWorkspace(value: DriveWorkspaces) {
        val owner = workspaceOwner ?: return
        if (owner != transferHistory.verifiedAccountScope() || value == driveWorkspaces) return
        driveWorkspaces = value
        workspaceStore.save(owner, value)
    }

    private fun forgetWorkspaceView() {
        workspaceOwner = null
        driveWorkspaces = DriveWorkspaces()
        presentation = DrivePresentation.load(prefs).available(folderStatsEnabled)
    }

    private suspend fun restoreDriveWorkspace() {
        val owner = transferHistory.verifiedAccountScope()
        val generation = sessionGeneration
        val saved = owner?.let { withContext(Dispatchers.IO) { workspaceStore.load(it) } } ?: DriveWorkspaces()
        if (generation != sessionGeneration || owner != transferHistory.verifiedAccountScope()) return
        workspaceOwner = owner
        driveWorkspaces = saved
        val tab = saved.activeTab()?.takeIf { startupPage == Page.Files }
        location = if (startupPage == Page.Library) libraryHome else tab?.let(::workspaceLocation) ?: home
        if (tab != null) presentation = tab.presentation.available(folderStatsEnabled)
        query = tab?.filter.orEmpty()
    }

    fun createWorkspaceTab(anchor: DriveWorkspaceAnchor?) {
        val owner = driveActivityOwner() ?: return
        if (location.drivePath.isEmpty() || driveWorkspaces.tabs.size >= DriveWorkspaces.LIMIT) return
        val route = currentFolderRoute() ?: FolderRoute(emptyList())
        if (workspaceOwner == null) workspaceOwner = owner
        val previous = driveWorkspaces.tabs.ifEmpty {
            listOf(DriveWorkspaceTab(UUID.randomUUID().toString(), route, presentation, query, anchor))
        }
        val tab = DriveWorkspaceTab(UUID.randomUUID().toString(), route, presentation)
        saveWorkspace(DriveWorkspaces(previous + tab, tab.id))
        activateWorkspace(tab, verify = false)
    }

    fun selectWorkspaceTab(id: String) {
        val tab = driveWorkspaces.tabs.firstOrNull { it.id == id } ?: return
        if (driveActivityOwner() != workspaceOwner || location.workspaceTabId == id) return
        saveWorkspace(driveWorkspaces.copy(active = id))
        activateWorkspace(tab, verify = true)
    }

    fun closeWorkspaceTab(id: String) {
        if (driveActivityOwner() == null || driveActivityOwner() != workspaceOwner) return
        val next = driveWorkspaces.tabs.filterNot { it.id == id }
        if (id != driveWorkspaces.active) {
            saveWorkspace(driveWorkspaces.copy(tabs = next))
            return
        }
        val replacement = next.firstOrNull()
        saveWorkspace(DriveWorkspaces(next, replacement?.id))
        if (replacement == null) {
            presentation = DrivePresentation.load(prefs).available(folderStatsEnabled)
            navigateTo(location.copy(workspaceTabId = null))
        } else activateWorkspace(replacement, verify = true)
    }

    fun workspaceAnchor(target: WorkspaceLocation): DriveWorkspaceAnchor? =
        driveWorkspaces.tabs.firstOrNull { it.id == target.workspaceTabId && it.route.id == target.folder?.id.orEmpty() }?.anchor

    fun saveWorkspaceAnchor(target: WorkspaceLocation, value: DriveWorkspaceAnchor) {
        val tab = currentWorkspaceTab() ?: return
        if (target === location && value.fileId != null) saveWorkspace(driveWorkspaces.update(tab.copy(anchor = value)))
    }

    private fun activateWorkspace(tab: DriveWorkspaceTab, verify: Boolean) {
        presentation = tab.presentation.available(folderStatsEnabled)
        navigateTo(workspaceLocation(tab), tab.filter)
        if (verify) verifyWorkspaceRoute()
    }

    private fun verifyWorkspaceRoute() {
        val entry = currentWorkspaceTab() ?: return
        if (entry.route.id.isEmpty()) return
        val origin = location
        val stamp = accountSession()
        val generation = sessionGeneration
        viewModelScope.launch(AccountSessions.bind(stamp)) {
            var resolved: FolderRoute? = null
            for (length in entry.route.folders.size downTo 1) {
                val known = entry.route.folders.take(length)
                try {
                    resolved = resolveFolderRoute(known.last().id)
                    break
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (missing: FolderUnavailable) {
                    if (missing.id !in known.map(Folder::id)) return@launch
                } catch (error: CloudError) {
                    if (error.code !in setOf("request", "not_found")) return@launch
                    val parent = known.dropLast(1).lastOrNull()?.id.orEmpty()
                    val list = try {
                        val listing = readWithRetry("files", "parent" to parent) as? JSONArray ?: return@launch
                        listing.files()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        return@launch
                    }
                    if (list.any { it.folder && it.id == known.last().id }) return@launch
                } catch (_: Exception) {
                    return@launch
                }
            }
            val live = currentWorkspaceTab() ?: return@launch
            if (origin !== location || generation != sessionGeneration || stamp != accountSession() || live.id != entry.id) return@launch
            val route = resolved ?: FolderRoute(emptyList())
            if (route != live.route) {
                val sameFolder = route.id == live.route.id
                val updated = live.copy(route = route, anchor = live.anchor.takeIf { sameFolder },
                    filter = if (sameFolder) live.filter else "")
                saveWorkspace(driveWorkspaces.update(updated))
                activateWorkspace(updated, verify = false)
                if (!sameFolder) notice = appString(R.string.workspace_tab_missing)
            }
        }
    }

    suspend fun folderShortcuts() = withVerifiedAccountData { folderShortcuts.load(it) }

    private fun recordFolderVisit() {
        if (recordedFolderLocation === location) return
        val route = currentFolderRoute() ?: return
        recordedFolderLocation = location
        updateFolderHistory { owner -> folderShortcuts.visit(owner, route) }
    }

    private fun updateFolderHistory(operation: (String) -> Unit) {
        val owner = driveActivityOwner() ?: return
        val stamp = accountSession()
        viewModelScope.launch(folderHistoryDispatcher) {
            try {
                val sessions = accounts
                sessions.access(stamp) { operation(owner) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Directory navigation does not depend on writing its local history.
            }
        }
    }

    private class FolderUnavailable(val id: String) : Exception(appString(R.string.folder_shortcut_unavailable))

    internal suspend fun subtitleFolderRoute(access: PlaybackAccess, parent: String): List<Folder> {
        if (access != playbackAccess() || parent.isBlank()) return emptyList()
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        if (privacy?.state?.value?.locked == true) return emptyList()
        val result = withContext(AccountSessions.bind(access.stamp)) { resolveFolderRoute(parent).folders }
        if (access != playbackAccess() || privacy?.state?.value?.locked == true || privacy?.accessEpoch != epoch)
            return emptyList()
        return result
    }

    private suspend fun resolveFolderRoute(
        id: String,
        excluded: Set<String> = emptySet(),
        verifyAllLinks: Boolean = false,
    ): FolderRoute {
        val folders = mutableListOf<Folder>()
        val current = currentCoroutineContext()
        visitDrivePath(id, checkpoint = { current.ensureActive() }) { node, info ->
            if (node in excluded) throw IllegalArgumentException(appString(R.string.folder_target_invalid))
            val kind = info.stringOrNull("kind")
            if (kind != null && !kind.endsWith("folder", ignoreCase = true)) throw FolderUnavailable(node)
            if (info.stringOrNull("id")?.let { it != node } == true) throw FolderUnavailable(node)
            folders += Folder(node, info.getString("name"))
        }
        folders.reverse()
        val first = if (verifyAllLinks) 0 else maxOf(0, folders.lastIndex)
        for (index in first until folders.size) {
            val parent = folders.getOrNull(index - 1)?.id.orEmpty()
            val row = readWithRetry("files", "parent" to parent) as? JSONArray
                ?: error(appString(R.string.search_path_unavailable))
            if (row.files().none { it.folder && it.id == folders[index].id }) {
                throw FolderUnavailable(folders[index].id)
            }
        }
        return FolderRoute(folders)
    }

    fun openLauncherFolder(id: String, allowed: () -> Boolean) {
        work(appString(R.string.search_locating_folder), action = { resolveFolderRoute(id) }) { route ->
            if (allowed()) {
                val target = route.folders.fold(home) { parent, folder ->
                    WorkspaceLocation(Page.Files, folder, parent = parent)
                }
                navigate(target)
            }
        }
    }

    fun dismissWatching(owner: String, record: WatchRecord, finished: Boolean) {
        if (playbackAccess()?.owner != owner || page != Page.Library) return
        watchHistory.dismiss(owner, record, finished)
        WorkspaceWidget.refresh(getApplication())
        refresh()
    }

    fun launcherResume(): WatchRecord? {
        val owner = accountSession()?.account?.coreOwner ?: return null
        if (playbackAccess() == null) return null
        val recent = if (displayedWatchOwner == owner) watchRecords else watchHistory.cached(owner)
        val device = driveActivityOwner() ?: return null
        val (available, finished) = watchHistory.shelf(device, recent.associateBy { it.fileId } to emptySet())
        return recent.firstOrNull { it.resumeMs > 0 && it.fileId in available && it.fileId !in finished }
    }

    suspend fun readFolderTargets(
        term: String,
        browse: FolderRoute,
        cursor: FolderTargetCursor?,
        excluded: Set<String>,
    ): FolderTargetPage {
        val stamp = accountSession()
        val owner = driveActivityOwner()
        val options = DrivePresentation(sort = FileSort.Name, descending = false)
        val pageLimit = 24
        return withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
            val indexed = if ((cursor == null || cursor.snapshot != null) && api.supportsFilteredDriveSearch) {
                try {
                    api.readIndexedMatches(term, options, cursor?.after, folderStats = false,
                        filters = DriveSearchFilters(directoriesOnly = true), snapshot = cursor?.snapshot, limit = pageLimit)
                } catch (error: CloudError) {
                    if (error.code in setOf("auth", "owner_changed", "cancelled")) throw error
                    null
                }
            } else null
            if (indexed == null) {
                val listing = owner?.let { readSavedDriveDirectory(it, browse.id) } ?: readDriveFolder(browse.id)
                val folders = listing.filter { it.folder && it.id !in excluded && it.name.contains(term, ignoreCase = true) }
                    .sortedWith(options.fileOrder())
                val offset = if (cursor?.snapshot == null) cursor?.offset ?: 0 else 0
                val files = folders.drop(offset).take(pageLimit).map { FolderTarget(it, FolderRoute(browse.folders + Folder(it.id, it.name))) }
                val next = (offset + files.size).takeIf { it < folders.size }?.let { FolderTargetCursor(offset = it) }
                return@withContext FolderTargetPage(files, next, indexed = false, restarted = cursor?.snapshot != null)
            }
            val matches = indexed.matches
            val known = owner?.let { runCatching { folderShortcuts.load(it) }.getOrNull() } ?: FolderShortcutsSnapshot()
            val paths = (listOf(FolderRoute(emptyList()), browse) + known.visited + known.pinned + known.targets)
                .associateBy(FolderRoute::id)
            val files = matches.files.mapNotNull { file ->
                if (file.id in excluded) return@mapNotNull null
                val path = paths[file.parentId]?.let { FolderRoute(it.folders + Folder(file.id, file.name)) }
                if (path?.folders?.any { it.id in excluded } == true) null else FolderTarget(file, path)
            }
            val next = matches.files.lastOrNull()?.takeIf { matches.hasNext }?.let {
                FolderTargetCursor(after = it, snapshot = checkNotNull(indexed.snapshot))
            }
            FolderTargetPage(files, next, indexed = true, restarted = indexed.snapshotChanged)
        }.also {
            if (owner != driveActivityOwner() || accountSession() != stamp) throw CancellationException()
        }
    }

    suspend fun reviewFolderTarget(id: String, excluded: Set<String>): FolderRoute {
        val stamp = accountSession()
        val generation = sessionGeneration
        val route = withContext(AccountSessions.bind(stamp)) { resolveFolderRoute(id, excluded) }
        if (sessionGeneration != generation || accountSession() != stamp) throw CancellationException()
        return route
    }

    fun relocateTo(
        files: List<CloudFile>,
        operation: String,
        reviewed: FolderRoute,
        label: String,
        done: String,
    ) {
        require(operation == "move" || operation == "copy")
        val excluded = files.filter(CloudFile::folder).mapTo(mutableSetOf(), CloudFile::id)
        if (operation == "move") {
            val parentHint = mutationParentHint()
            val access = batchAccess() ?: return mutationAccountUnavailable()
            startMutation(access, label, completed = { result ->
                if (result.changedItems.isNotEmpty()) updateFolderHistory { owner -> folderShortcuts.rememberTarget(owner, reviewed) }
            }) {
                val actual = resolveFolderRoute(reviewed.id, excluded, verifyAllLinks = true)
                check(actual == reviewed) { appString(R.string.folder_target_changed) }
                val steps = mutationRemote.sources(files, parentHint).filter { it.position.parent != actual.id }.map {
                    BatchStep(BatchKind.Move, it, it.position.copy(parent = actual.id))
                }
                BatchRecord(BatchKind.Move, steps)
            }
            return
        }
        work(label, action = {
            val current = resolveFolderRoute(reviewed.id, excluded, verifyAllLinks = true)
            check(current == reviewed) { appString(R.string.folder_target_changed) }
            io(operation, "ids" to files.map(CloudFile::id), "parent" to current.id)
            current
        }) { target ->
            updateFolderHistory { owner -> folderShortcuts.rememberTarget(owner, target) }
            invalidateIndexSync()
            clearSelection()
            refresh()
            notice = done
        }
    }

    suspend fun readFolderCoverPath(rootId: String, parentId: String): List<String>? {
        val generation = sessionGeneration
        val parents = mutableListOf<String>()
        return try {
            visitDrivePath(parentId, rootId, checkpoint = { check(generation == sessionGeneration) }) { id, _ ->
                parents += id
            }
            parents.asReversed().takeIf { generation == sessionGeneration }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    fun openAncestor(ancestor: WorkspaceLocation) {
        if (generateSequence(location.parent) { it.parent }.any { it === ancestor }) navigate(ancestor)
    }

    fun searchDrive(text: String = "", filters: DriveSearchFilters = DriveSearchFilters()) {
        if (page != Page.Files || location.search != null) return
        if (hasDriveListing && !loading && loadError == null) searchCatalogs[folder.id] = CompletableDeferred(entries)
        navigate(WorkspaceLocation(Page.Files, parent = location, search = DriveSearch(folder, text.trim(), filters = filters)))
    }

    fun setSearchFilters(filters: DriveSearchFilters, scope: DriveSearchScope? = null) {
        val search = location.search ?: return
        applySearchCriteria(search, query, scope ?: search.scope, filters)
    }

    fun applySavedDriveSearch(preset: SavedDriveSearch) {
        val search = location.search ?: return
        applySearchCriteria(search, preset.term, preset.scope, preset.filters)
    }

    private fun applySearchCriteria(search: DriveSearch, term: String, scope: DriveSearchScope, filters: DriveSearchFilters) {
        if (query == term && search.scope == scope && search.filters == filters) return
        query = term
        search.term = term
        search.scope = scope
        search.filters = filters
        resetSearchResults(search)
    }

    suspend fun loadSavedDriveSearches() = withVerifiedAccountData { owner -> savedDriveSearches.load(owner) }

    fun batchAccess(): BatchAccess? = driveActivityOwner()?.let { BatchAccess(it, sessionGeneration) }

    private fun mutationParentHint() = folder.id.takeIf { page == Page.Files && location.search == null }

    fun previewBatchRename(files: List<CloudFile>, options: RenameOptions, show: (BatchRenamePreview) -> Unit) =
        previewRename(files, show, options::names)

    fun renameWithHistory(file: CloudFile, name: String, access: BatchAccess) {
        val hint = mutationParentHint()
        startMutation(access, appString(R.string.ui_renaming)) {
            val sources = mutationRemote.sources(listOf(file), hint)
            val result = mutationRemote.previewRename(access, sources, listOf(name))
            result.record ?: error(appString(when (result.rows.single().problem) {
                RenameProblem.Invalid -> R.string.batch_invalid_name
                RenameProblem.Occupied, RenameProblem.Duplicate -> R.string.batch_problem_occupied
                RenameProblem.Changed -> R.string.batch_problem_changed
                null -> R.string.batch_unchanged
            }))
        }
    }

    private fun previewRename(files: List<CloudFile>, show: (BatchRenamePreview) -> Unit, names: (List<BatchItem>) -> List<String>) {
        val access = batchAccess() ?: return mutationAccountUnavailable()
        val hint = mutationParentHint()
        work(appString(R.string.batch_checking), action = {
            withContext(Dispatchers.IO) {
                try {
                    val sources = mutationRemote.sources(files, hint)
                    val targets = try { names(sources) } catch (_: IllegalArgumentException) {
                        error(appString(R.string.batch_bad_rule))
                    } catch (_: IndexOutOfBoundsException) {
                        error(appString(R.string.batch_bad_rule))
                    } catch (_: ArithmeticException) {
                        error(appString(R.string.batch_bad_rule))
                    }
                    mutationRemote.previewRename(access, sources, targets)
                } catch (failure: BatchCheck) {
                    error(appString(failure.problem.label))
                }
            }
        }, complete = show)
    }

    fun applyRename(preview: BatchRenamePreview) {
        val record = preview.record ?: return
        startMutation(preview.access, appString(R.string.ui_renaming)) { record }
    }

    fun trashWithHistory(files: List<CloudFile>, access: BatchAccess) {
        val hint = mutationParentHint()
        startMutation(access, appString(R.string.ui_moving_to_trash)) {
            BatchRecord(BatchKind.Trash, mutationRemote.sources(files, hint).map(::trashStep))
        }
    }

    val canScanDuplicates get() = api.supportsDriveDuplicates

    suspend fun scanDuplicates(access: BatchAccess, token: String, progress: (DuplicateProgress) -> Unit): DuplicateProgress {
        check(batchAccess() == access)
        val stamp = accountSession()
        val owner = driveActivityOwner()
        return withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
            check(canScanDuplicates) { appString(R.string.duplicate_core_required) }
            api.call("folder_stats_begin", "scan" to token)
            try {
                api.syncDriveIndex(listingCache, owner, token, reportUnavailable = true)
                var update: DuplicateProgress
                do {
                    ensureActive()
                    update = DuplicateProgress.from(api.call("drive_duplicate_scan", "scan" to token, "limit" to 8) as JSONObject)
                    withContext(Dispatchers.Main) {
                        if (batchAccess() != access) throw CancellationException()
                        progress(update)
                    }
                } while (update.remaining > 0)
                update
            } finally {
                runCatching { api.call("folder_stats_cancel", "scan" to token) }
            }
        }
    }

    suspend fun stopDuplicateScan(token: String) = withContext(Dispatchers.IO) {
        runCatching { api.call("folder_stats_cancel", "scan" to token) }
    }

    suspend fun duplicatePage(access: BatchAccess, snapshot: String, offset: Int, review: Boolean, group: DuplicateKey?): DuplicatePage {
        if (batchAccess() != access) throw CancellationException()
        val stamp = accountSession()
        val page = withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
            check(canScanDuplicates) { appString(R.string.duplicate_core_required) }
            val limit = if (group != null) 100 else 20
            DuplicatePage.from(api.call("drive_duplicate_page", "snapshot" to snapshot, "offset" to offset,
                "review" to review, "group" to group?.json(), "limit" to limit) as JSONObject)
        }
        if (batchAccess() != access) throw CancellationException()
        return page
    }

    fun trashReviewedCopies(
        access: BatchAccess,
        key: DuplicateKey,
        expected: List<BatchItem>,
        retained: List<BatchItem>,
        complete: (BatchRecord) -> Unit = {},
    ) {
        require(expected.isNotEmpty() && retained.isNotEmpty())
        val all = expected + retained
        require(all.map(BatchItem::id).distinct().size == all.size)
        require(all.all { !it.folder && !it.position.inTrash && it.revision.size == key.size.toString() &&
            it.gcid == key.gcid && it.revision.modified != null && it.reviewedPath?.startsWith('/') == true })
        startMutation(access, appString(R.string.ui_moving_to_trash), completed = complete) {
            BatchRecord(BatchKind.Trash, expected.map(::trashStep), retained = retained)
        }
    }

    private fun trashStep(item: BatchItem) = BatchStep(BatchKind.Trash, item, item.position.copy(inTrash = true))

    suspend fun mutationHistory() = withVerifiedAccountData { owner -> mutationJournal.history(owner) }

    fun pauseMutation() { if (mutationRunning) stopMutation = true }

    fun resumeMutation(access: BatchAccess, id: String, verifyOnly: Boolean = false) {
        startMutation(access, appString(R.string.batch_checking), verifyOnly = verifyOnly) {
            val records = mutationJournal.history(access.owner)
            val existing = records.first { it.id == id }
            check(records.none { it.undoOf == id }) { appString(R.string.batch_undo_started) }
            existing
        }
    }

    fun undoMutation(access: BatchAccess, id: String) {
        startMutation(access, appString(R.string.batch_undo)) {
            val records = mutationJournal.history(access.owner)
            records.firstOrNull { it.undoOf == id } ?: mutationRemote.reverse(records.first { it.id == id })
        }
    }

    private fun mutationAccountUnavailable() { notice = appString(R.string.batch_account_unavailable) }

    private fun startMutation(
        access: BatchAccess,
        label: String,
        verifyOnly: Boolean = false,
        completed: (BatchRecord) -> Unit = {},
        prepare: suspend () -> BatchRecord,
    ) {
        if (batchAccess() != access) return mutationAccountUnavailable()
        val owner = access.owner
        val stamp = accountSession()
        val sessions = accounts
        work(label, action = {
            stopMutation = false
            mutationRunning = true
            try {
                withContext(Dispatchers.IO) {
                    fun save(record: BatchRecord) {
                        sessions.access(stamp) { mutationJournal.save(owner, record) }
                    }
                    val plan = prepare()
                    val ids = plan.steps.mapTo(mutableSetOf()) { it.before.id }
                    plan.retained.mapTo(ids, BatchItem::id)
                    val conflicts = mutationJournal.history(owner).any { record ->
                        record.id != plan.id && record.steps.any { it.state == StepState.Sent && it.before.id in ids }
                    }
                    check(!conflicts) { appString(R.string.batch_problem_pending) }
                    save(plan)
                    DriveMutationRunner(mutationRemote, ::save).run(plan, verifyOnly) { stopMutation }
                }
            } catch (failure: BatchCheck) {
                error(appString(failure.problem.label))
            } finally {
                mutationRunning = false
            }
        }) { record ->
            val changed = record.changedItems
            if (changed.isNotEmpty() || record.hasInFlight) {
                favoritesAfterCommand("restore", emptyMap(), confirmed = false)
                invalidateIndexSync()
                clearSelection()
                refresh()
            }
            if (record.kind == BatchKind.Trash && changed.isNotEmpty()) {
                updateFolderHistory { folderShortcuts.prune(it, changed.mapTo(mutableSetOf(), BatchItem::id)) }
            }
            notice = appString(R.string.batch_summary, changed.size, record.remainingItems)
            completed(record)
        }
    }

    suspend fun saveDriveSearch(preset: SavedDriveSearch) =
        withVerifiedAccountData { owner -> savedDriveSearches.save(owner, preset) }

    suspend fun removeSavedDriveSearch(id: String) =
        withVerifiedAccountData { owner -> savedDriveSearches.remove(owner, id) }

    internal suspend fun <T> withVerifiedAccountData(operation: (String) -> T): T {
        val owner = driveActivityOwner() ?: throw TransferOwnerChanged()
        val generation = sessionGeneration
        val sessions = accounts
        val stamp = accountSession()
        val result = withContext(Dispatchers.IO) {
            sessions.access(stamp) { operation(owner) }
        }
        if (generation != sessionGeneration || owner != driveActivityOwner()) throw CancellationException()
        return result
    }

    private fun resetSearchResults(search: DriveSearch, debounce: Boolean = false) {
        search.resetPagination()
        entries = emptyList()
        searchStatus = null
        clearSelection()
        refresh(debounceSearch = debounce)
    }

    fun editQuery(text: String) {
        if (query == text) return
        query = text
        currentWorkspaceTab()?.let { saveWorkspace(driveWorkspaces.update(it.copy(filter = text, anchor = null))) }
        location.search?.let {
            it.term = text
            resetSearchResults(it, debounce = text.isNotBlank())
        }
    }

    fun changeSearchPage(forward: Boolean) {
        val search = location.search ?: return
        if (loading || selected.isNotEmpty()) return
        if (forward) {
            if (searchStatus?.hasNextPage != true) return
            search.cursors += entries.lastOrNull() ?: return
        } else if (search.cursors.removeLastOrNull() == null) return
        entries = emptyList()
        searchStatus = null
        refresh()
    }

    private fun discardSearchCatalog() {
        searchCatalogs.values.forEach { it.cancel() }
        searchCatalogs.clear()
    }

    private fun resetDriveSearch() {
        driveSearchRead?.cancel()
        driveSearchRead = null
        driveSearchMemory = null
        driveSearchFailure = null
        driveSearchUnsupportedAt = null
        indexedSearchMetadata = false
        driveSearchNeedsRefresh = false
    }

    private fun navigate(target: WorkspaceLocation) {
        if (location !== target) cancelOpening()
        if (location.libraryFileId != target.libraryFileId) {
            pendingHomeWork = null
            firstLibraryDetail = null
            if (!libraryMetadataLookupIsBatch) libraryMetadataLookup?.cancel()
            libraryMatchLoading = false
            clearRichLibraryDetails()
            clearLibraryAdultArtwork()
            clearLibraryFormat()
            libraryEpisodeLookup?.cancel()
            librarySeason = null
            libraryEpisodes = emptyMap()
        }
        if (location.libraryBrowse.isNsfwBrowse) location.facets = libraryNsfwFilter
        libraryNsfwFilter = target.facets
        if (page == Page.Library && target.page == Page.Library) {
            location = target
            return
        }
        val active = driveWorkspaces.activeTab()
        val plain = target.drivePath.isNotEmpty()
        val currentTab = currentWorkspaceTab()
        if (active != null && plain) {
            val route = FolderRoute(target.drivePath.mapNotNull(WorkspaceLocation::folder))
            val next = if (active.route.id == route.id) active.copy(route = route)
                else active.copy(route = route, filter = "", anchor = null)
            saveWorkspace(driveWorkspaces.update(next))
            presentation = next.presentation.available(folderStatsEnabled)
            navigateTo(target.copy(workspaceTabId = next.id), next.filter)
        } else {
            if (currentTab != null) presentation = DrivePresentation.load(prefs).available(folderStatsEnabled)
            navigateTo(target)
        }
    }

    private fun navigateTo(target: WorkspaceLocation, filter: String = target.search?.term.orEmpty()) {
        if (target !== location) cancelOpening()
        displayedDirectory?.let { recentDirectories.put(it, entries) }
        if (generateSequence(target) { it.parent }.none { it.search != null || it.returnTo?.search != null }) {
            discardSearchCatalog()
            if ((driveSearchMemory?.rows?.length() ?: 0) > 4_000) driveSearchMemory = null
        }
        if (signedIn) loading = true
        val libraryScope = playbackAccess()?.let(::libraryPresentationScope)
        val keepLibrary = libraryScope != null && libraryScope == displayedLibraryScope &&
            getApplication<Application>().appPrivacy?.state?.value?.locked != true
        location = target
        clearContent(keepLibrary)
        query = filter
        refresh()
    }

    fun back(): Boolean {
        if (selected.isNotEmpty()) {
            clearSelection()
            return true
        }
        if (location.search == null && query.isNotBlank()) {
            editQuery("")
            return true
        }
        val parent = location.returnTo ?: location.parent ?: return false
        navigate(parent)
        return true
    }

    fun select(file: CloudFile) {
        selected = if (file.id in selected) selected - file.id else selected + file.id
    }

    fun selectVisible() {
        val ids = visibleEntries.map(CloudFile::id).toSet()
        selected = if (ids.all(selected::contains)) selected - ids else selected + ids
    }

    fun clearSelection() { selected = emptySet() }

    private fun clearContent(keepLibrary: Boolean = false) {
        clearRichLibraryDetails()
        clearLibraryAdultArtwork()
        libraryMetadataLookup?.cancel()
        pendingHomeWork = null
        firstLibraryDetail = null
        firstLibraryPage = null
        if (!keepLibrary) {
            displayedLibraryScope = null
            library = null
        }
        libraryCategory = LibraryCategory.All
        libraryLabel = null
        libraryRandomSeed = null
        libraryTerm = ""
        libraryNsfwExpanded = prefs.getBoolean(LIBRARY_NSFW_EXPANDED_DEFAULT, false)
        libraryNsfwFilter = LibraryNsfwFilter()
        librarySeason = null
        libraryEpisodeLookup?.cancel()
        libraryEpisodes = emptyMap()
        if (!libraryCacheStatus.value.running) {
            libraryIncompleteSources = emptySet()
            libraryScanPreviews = emptyMap()
        }
        routeLibraryProgress = null
        savedVideoQueue = null
        watchRecords = emptyList()
        displayedWatchOwner = null
        nextWatchPage = null
        cachedWatchRecords = false
        fileReveal = null
        displayedDirectory = null
        stopFolderStats()
        entries = emptyList()
        records = emptyList()
        searchStatus = null
        selected = emptySet()
        query = ""
    }

    private fun expireSession(message: String?) {
        if (!signedIn || renewingSession || signingOut) return
        val profile = accountSession()?.account ?: return
        // Keep only the already visible, verified workspace while credentials rotate.
        // The old stamp is still revoked immediately and no old actions can run.
        val previousRoute = location
        val previousLibrary = library
        val previousEntries = entries
        val previousQuery = query
        renewingSession = true
        starting = true
        parkUnstartedTransfers(profile.dataScope)
        stopAccountWork()
        authError = message
        val detached = discardTransfers()
        viewModelScope.launch {
            try {
                activeTransferJob?.join()
                detached.forEach { it.join() }
                val restored = withContext(Dispatchers.IO) { retryAccountPassword(profile) }
                if (restored != null) {
                    authError = null
                    readAccountProfiles()
                    check(restored.account.dataScope == profile.dataScope)
                    reopenAccountWork(restored)
                    when (previousRoute.page) {
                        Page.Library -> {
                            location = generateSequence(previousRoute) { it.parent }
                                .firstOrNull { it.libraryBrowse == null && it.libraryFileId == null } ?: libraryHome
                            library = previousLibrary?.takeIf { it.owner == profile.dataScope }
                        }
                        Page.Files -> {
                            location = previousRoute
                            entries = previousEntries
                            query = previousQuery
                        }
                        else -> Unit
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                signedIn = false
                accounts.unpublish()
                authError = (error as? CloudError)?.message ?: message
                challenge = (error as? CloudError)?.challenge
            } finally {
                signingOut = false
                starting = false
                signInRequired = !signedIn
                renewingSession = false
                if (signedIn) {
                    startNextTransfer()
                    refresh()
                    verifyWorkspaceRoute()
                }
            }
        }
    }

    var checkingSession by state.property(false)
        private set

    fun loadDrawerAccount() {
        if (checkingSession || renewingSession || getApplication<DroidApplication>().appPrivacy.state.value.locked) return
        val request = requestAccount() ?: return
        checkingSession = true
        viewModelScope.launch {
            try {
                request.await()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (request === accountRequest && error is CloudError && error.code == "auth") expireSession(error.message)
            } finally {
                if (accountRequest === request) checkingSession = false
            }
        }
    }

    private fun requestAccount(force: Boolean = false): Deferred<Unit>? {
        if (!signedIn || signingOut) return null
        accountRequest?.takeIf { it.isActive }?.let { return it }
        if (!force && accountReadAt?.let { SystemClock.elapsedRealtime() - it < DRAWER_REFRESH_INTERVAL_MS } == true) return null
        val owner = transferHistory.verifiedAccountScope()
        val generation = sessionGeneration
        return viewModelScope.async<Unit>(AccountSessions.bind(accountSession())) {
            val response = readWithRetry("account") as? JSONObject ?: error(appString(R.string.ui_load_failed))
            if (!signedIn || signingOut || generation != sessionGeneration || owner != transferHistory.verifiedAccountScope()) return@async
            val profile = DrawerAccountData.from(response)
            drawerAccount = profile
            accountReadAt = SystemClock.elapsedRealtime()
            if (owner != null) withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                runCatching {
                    transferHistory.withOwner {
                        context.ensureActive()
                        if (owner == transferHistory.verifiedAccountScope()) accountCache.save(owner, profile)
                    }
                }
            }
        }.also { accountRequest = it }
    }

    private suspend fun restoreDrawerAccount() {
        val owner = transferHistory.verifiedAccountScope() ?: return
        val profile = withContext(Dispatchers.IO) { accountCache.load(owner) }
        if (owner == transferHistory.verifiedAccountScope()) drawerAccount = profile
    }

    private fun resetDrawerAccount() {
        checkingSession = false
        accountRequest?.cancel()
        accountRequest = null
        accountReadAt = null
        drawerAccount = null
    }

    fun loadDrawerFavorites() {
        if (signedIn && !signingOut) requestFavorites(force = false)
    }

    private fun resetDrawerFavorites() {
        favoritesRevision++
        favoritesRequest?.cancel()
        favoritesRequest = null
        favoritesReadAt = null
        favoritesOwner = null
        favoritesCacheWrite = null
        drawerFavorites = emptyList()
        drawerFavoritesLoading = false
        drawerFavoritesLoaded = false
        drawerFavoritesError = null
    }

    private fun publishFavorites(files: List<CloudFile>) {
        drawerFavorites = files
        drawerFavoritesLoaded = true
        if (page == Page.Favorites) {
            displayedDirectory = Directory(transferHistory.verifiedAccountScope(), "", true)
            entries = if (canScanFolders) withKnownStats(files) else files
        }
    }

    private fun requestFavorites(force: Boolean): Deferred<List<CloudFile>>? {
        val owner = transferHistory.verifiedAccountScope()
        if (owner != favoritesOwner) {
            if (page == Page.Favorites && drawerFavoritesLoaded) {
                displayedDirectory = null
                entries = emptyList()
            }
            resetDrawerFavorites()
            favoritesOwner = owner
        }
        favoritesRequest?.takeIf { it.isActive }?.let { return it }
        if (!force && favoritesReadAt?.let { SystemClock.elapsedRealtime() - it < DRAWER_REFRESH_INTERVAL_MS } == true) return null
        val revision = favoritesRevision
        val ticket = listingCache.beginRead()
        fun current() = revision == favoritesRevision && signedIn && !signingOut && owner == transferHistory.verifiedAccountScope()
        drawerFavoritesLoading = true
        drawerFavoritesError = null
        return viewModelScope.async(AccountSessions.bind(accountSession())) {
            try {
                if (!drawerFavoritesLoaded && owner != null) {
                    favoritesCacheWrite?.join()
                    val saved = withContext(Dispatchers.IO) { listingCache.read(owner, "", favorites = true) }
                    if (saved != null && current()) publishFavorites(saved)
                }
                val result = readWithRetry("starred") as? JSONArray ?: error(appString(R.string.ui_load_failed))
                val files = withContext(Dispatchers.Default) {
                    (0 until result.length()).map { index ->
                        ensureActive()
                        CloudFile.from(result.getJSONObject(index)).copy(starred = true)
                    }
                }
                if (!current()) throw CancellationException()
                publishFavorites(files)
                favoritesReadAt = SystemClock.elapsedRealtime()
                if (owner != null) withContext(Dispatchers.IO) {
                    listingCache.write(owner, "", files, ticket, favorites = true)
                }
                files
            } catch (error: Exception) {
                if (error !is CancellationException && current()) {
                    favoritesReadAt = null
                    drawerFavoritesError = error.message ?: appString(R.string.ui_load_failed)
                    if (error is CloudError && error.code == "auth") expireSession(error.message)
                }
                throw error
            } finally {
                if (revision == favoritesRevision) drawerFavoritesLoading = false
            }
        }.also { favoritesRequest = it }
    }

    private suspend fun refreshFavorites(fresh: Boolean) {
        val request = requestFavorites(force = fresh)
        if (drawerFavoritesLoaded) publishFavorites(drawerFavorites)
        val files = request?.await() ?: drawerFavorites
        displayDriveListing(files, fresh)
    }

    fun refresh(freshStats: Boolean = false, debounceSearch: Boolean = false, forceSearch: Boolean = false,
        moreHistory: Boolean = false, librarySourceId: String? = null, userInitiatedLibraryScan: Boolean = false): Job? {
        if (!signedIn) return null
        loadJob?.cancel()
        checkingLibraryIndex = false
        stopFolderStats()
        if (freshStats && canScanFolders) scopedStats.values.forEach { it.freshUntil = 0 }
        val generation = ++loadGeneration
        val currentPage = page
        val parent = folder.id
        val share = shareBrowser
        val shareParent = location.folder?.id.orEmpty()
        loadError = null
        if (currentPage == Page.Tasks && taskTab != TaskTab.Cloud) {
            loading = false
            return null
        }
        loading = true
        loadJob = viewModelScope.launch(AccountSessions.bind(accountSession())) {
            try {
                when (currentPage) {
                    Page.Favorites -> refreshFavorites(freshStats)
                    Page.Files -> if (location.search != null) {
                        refreshDriveSearch(debounceSearch, forceSearch)
                    } else refreshDriveDirectory(parent, freshStats)
                    Page.Trash -> entries = readWithRetry("trash").files()
                    Page.Tasks -> records = readWithRetry("tasks").objects()
                    Page.Shares -> records = readWithRetry("shares").objects()
                    Page.Account -> requestAccount(force = freshStats)?.await()
                    Page.Recent -> {
                        val events = readWithRetry("events").objects()
                        if (generation != loadGeneration) return@launch
                        records = events
                    }
                    Page.WatchHistory -> refreshWatchHistory(moreHistory)
                    Page.Library -> refreshLibrary(librarySourceId, userInitiatedLibraryScan)
                    Page.SharedFiles -> if (share != null) {
                        entries = readWithRetry(
                            "share_folder", "share" to share.id, "token" to share.token,
                            "parent" to shareParent,
                        ).files()
                    }
                }
                selected = selected.intersect(entries.map(CloudFile::id).toSet())
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (generation != loadGeneration) return@launch
                if (error is CloudError && error.code == "auth") {
                    expireSession(error.message)
                } else {
                    if (currentPage == Page.WatchHistory && error is CloudError &&
                        error.code in setOf("owner_changed", "owner_unavailable")) {
                        watchRecords = emptyList()
                        displayedWatchOwner = null
                        nextWatchPage = null
                        cachedWatchRecords = false
                    }
                    loadError = error.message
                    failPendingStats()
                }
            } finally {
                if (generation == loadGeneration) loading = false
            }
        }
        return loadJob
    }

    private suspend fun refreshDriveSearch(debounce: Boolean, force: Boolean) {
        val search = location.search ?: return
        val text = query.trim()
        val filters = search.filters
        val supportsFilters = searchFiltersSupported ?: withContext(Dispatchers.IO) {
            api.supportsFilteredDriveSearch
        }.also { searchFiltersSupported = it }
        if (text.isEmpty() && !filters.isActive) {
            entries = emptyList()
            searchStatus = null
            return
        }
        val owner = transferHistory.verifiedAccountScope()
        if (filters.isActive) {
            indexedSearchMetadata = supportsFilters
            if (!indexedSearchMetadata) {
                publishSearch(DriveSearchMatches(emptyList(), 0, false), complete = false,
                    failure = appString(R.string.search_filters_unavailable))
                return
            }
            val scopedFilters = if (search.scope == DriveSearchScope.CurrentFolder) {
                filters.copy(scope = DriveSearchDirectory(search.origin.id))
            } else filters
            indexedDriveSearch(search, owner, text, listingPresentation, debounce, force, scopedFilters)
            return
        }
        if (search.scope == DriveSearchScope.CurrentFolder) {
            val parent = search.origin.id
            val catalog = searchCatalogs[parent]?.takeUnless { it.isCancelled || force } ?: viewModelScope.async(Dispatchers.IO + AccountSessions.bind(accountSession())) {
                if (!force && owner != null) readSavedDriveDirectory(owner, parent)?.let { return@async it }
                readWithRetry("files", "parent" to parent).files()
            }.also { searchCatalogs[parent] = it }
            publishSearch(catalog.await().searchMatches(text, listingPresentation, search.cursors.lastOrNull()), complete = true)
            return
        }

        val indexUnsupported = driveSearchUnsupportedAt?.let { SystemClock.elapsedRealtime() - it < DRIVE_SEARCH_FRESH_MS } == true
        indexedSearchMetadata = (!indexUnsupported || force) && withContext(Dispatchers.IO) { api.supportsDriveSearch }
        if (indexedSearchMetadata) {
            try {
                indexedDriveSearch(search, owner, text, listingPresentation, debounce, force)
                driveSearchUnsupportedAt = null
                return
            } catch (error: CloudError) {
                // Some accounts/servers cannot supply the stable identity or watermark required by the index.
                if (error.code != "index_unavailable") throw error
                driveSearchUnsupportedAt = SystemClock.elapsedRealtime()
                if (search.indexedAt != null) search.cursors.clear()
                search.indexedAt = null
                indexedSearchMetadata = false
            }
        }

        val options = listingPresentation
        val after = search.cursors.lastOrNull()
        val memory = driveSearchMemory?.takeIf { it.owner == owner }
        val memoryMatches = memory?.rows?.searchMatches(text, options, after)
        val saved = if (memoryMatches == null) readDriveSearchCache(owner, text, options, after) else null
        val fullMatches = memoryMatches ?: saved?.matches
        val time = memory?.time ?: saved?.time ?: 0
        val fresh = fullMatches != null && System.currentTimeMillis() - time in 0 until DRIVE_SEARCH_FRESH_MS
        if (!force && !driveSearchNeedsRefresh && fresh) {
            publishSearch(checkNotNull(fullMatches), complete = true, cached = saved != null, sessionOnly = memoryMatches != null)
            return
        }
        val recentFailure = driveSearchFailure?.takeIf {
            !force && SystemClock.elapsedRealtime() - it.first < 15_000L
        }?.second
        coroutineScope {
            var available = fullMatches ?: DriveSearchMatches(emptyList(), 0, false)
            fun showAvailable(failure: String?) {
                publishSearch(available, complete = fullMatches != null, cached = saved != null,
                    updating = failure == null, failure = failure, sessionOnly = memoryMatches != null)
            }

            // Local discovery and cloud refresh run independently. A complete snapshot always wins.
            val local = if (fullMatches == null) launch {
                availableDriveMatches(search, owner, text, options, after) { found ->
                    available = found
                    showAvailable(recentFailure)
                }
            } else null
            if (fullMatches != null) showAvailable(recentFailure)
            if (recentFailure != null) return@coroutineScope

            if (debounce) delay(350)
            try {
                val update = requestDriveSearch(owner).await()
                val matches = update.rows?.searchMatches(text, options, after)
                    ?: readDriveSearchCache(owner, text, options, after)?.matches ?: error(appString(R.string.search_update_failed))
                local?.cancel()
                publishSearch(matches, complete = true, sessionOnly = update.rows != null)
            } catch (error: Exception) {
                if (error is CancellationException || (error as? CloudError)?.code == "auth") throw error
                val message = error.message ?: appString(R.string.search_update_failed)
                driveSearchFailure = SystemClock.elapsedRealtime() to message
                local?.join()
                showAvailable(message)
            }
        }
    }

    private suspend fun indexedDriveSearch(search: DriveSearch, owner: String?, text: String, options: DrivePresentation,
        debounce: Boolean, force: Boolean, filters: DriveSearchFilters? = null) = coroutineScope {
        var after = search.cursors.lastOrNull()
        val generation = sessionGeneration
        val revision = DriveSearchCache.cleared.value
        val withFolderStats = hasListingFolderStats
        fun checkOwner() {
            if (generation != sessionGeneration || !signedIn || signingOut || owner != transferHistory.verifiedAccountScope() ||
                revision != DriveSearchCache.cleared.value) throw CancellationException()
        }
        suspend fun readPage(cursor: CloudFile?): DriveSearchCachedMatches? {
            val snapshot = search.indexedSnapshot
            return withContext(Dispatchers.IO) {
                api.readIndexedMatches(text, options, cursor, withFolderStats, filters, snapshot)
            }.also { checkOwner() }
        }
        suspend fun cachedPage(refreshed: Boolean = false): DriveSearchCachedMatches? {
            var page = readPage(if (refreshed) null else after) ?: return null
            val changed = if (filters != null) page.snapshotChanged else search.indexedAt != page.time
            if (after != null && (refreshed || changed)) {
                // A cursor belongs to its sorted snapshot. Restart at page one if it has changed.
                if (!refreshed && filters == null) page = readPage(null) ?: return null
                after = null
                search.cursors.clear()
            }
            search.indexedAt = page.time
            search.indexedSnapshot = page.snapshot
            return page
        }

        var available = DriveSearchMatches(emptyList(), 0, false)
        var complete = false
        var sessionOnly = false
        var failure = driveSearchFailure?.takeIf {
            filters == null && !force && SystemClock.elapsedRealtime() - it.first < 15_000L
        }?.second
        fun show(updating: Boolean) {
            checkOwner()
            publishSearch(available, complete, cached = complete && !sessionOnly, updating = updating, failure = failure,
                sessionOnly = sessionOnly)
        }
        var local: Job? = null
        suspend fun showFallback() {
            if (filters != null || complete || local != null) return
            val memory = driveSearchMemory?.takeIf { it.owner == owner }?.rows?.searchMatches(text, options, after)
            val matches = memory ?: readDriveSearchCache(owner, text, options, after)?.matches
            checkOwner()
            if (matches != null) {
                available = matches
                complete = true
                sessionOnly = memory != null
            } else {
                local = launch {
                    availableDriveMatches(search, owner, text, options, after) {
                        if (!complete) {
                            available = it
                            show(updating = failure == null)
                        }
                    }
                }
            }
        }
        try {
            val cached = cachedPage()
            if (cached == null) {
                if (filters != null) {
                    after = null
                    search.resetPagination()
                }
                // Existing installs may have a complete JSONL snapshot while Rust backfills filenames.
                showFallback()
            } else {
                available = cached.matches
                complete = true
                if (!force && !driveSearchNeedsRefresh && System.currentTimeMillis() - cached.time in 0 until DRIVE_SEARCH_FRESH_MS) {
                    failure = null
                    show(updating = false)
                    return@coroutineScope
                }
            }
            show(updating = failure == null)
            if (failure != null) return@coroutineScope
            if (debounce) delay(350)
            synchronizeIndex().await()
            val updated = cachedPage(refreshed = true)
            if (updated == null && filters != null) {
                search.resetPagination()
                publishSearch(DriveSearchMatches(emptyList(), 0, false), complete = false,
                    failure = appString(R.string.search_filtered_coverage_unavailable))
                return@coroutineScope
            }
            checkNotNull(updated) { appString(R.string.search_update_failed) }
            local?.cancel()
            driveSearchNeedsRefresh = false
            driveSearchFailure = null
            publishSearch(updated.matches, complete = true)
        } catch (error: Exception) {
            val code = (error as? CloudError)?.code
            if (error is CancellationException || code == "auth" || (code == "index_unavailable" && filters == null)) throw error
            showFallback()
            failure = error.message ?: appString(R.string.search_update_failed)
            if (filters == null) driveSearchFailure = SystemClock.elapsedRealtime() to checkNotNull(failure)
            local?.join()
            show(updating = false)
        }
    }

    private suspend fun List<CloudFile>.searchMatches(text: String, options: DrivePresentation, after: CloudFile?): DriveSearchMatches =
        withContext(Dispatchers.Default) {
            val matching = DriveSearchMatcher(text, options, after)
            for (file in this@searchMatches) {
                ensureActive()
                matching.accept(file)
            }
            matching.matches()
        }

    private suspend fun JSONArray.searchMatches(text: String, options: DrivePresentation, after: CloudFile?): DriveSearchMatches =
        withContext(Dispatchers.Default) {
            val matching = DriveSearchMatcher(text, options, after)
            for (index in 0 until length()) {
                ensureActive()
                val row = getJSONObject(index)
                if (row.getString("name").contains(text, ignoreCase = true)) matching.accept(CloudFile.from(row))
            }
            matching.matches()
        }

    private suspend fun availableDriveMatches(search: DriveSearch, owner: String?, text: String, options: DrivePresentation,
        after: CloudFile?, publish: (DriveSearchMatches) -> Unit) {
        val memory = recentDirectories.snapshot().filterKeys { it.owner == owner && !it.favorites }
        val origin = searchCatalogs[search.origin.id]?.takeIf { it.isCompleted && !it.isCancelled }?.await()
        withContext(Dispatchers.IO) {
            val directories = DriveDirectoryQueue(search.origin.id)
            directories.enqueue("")
            memory.keys.toList().asReversed().forEach { directories.enqueue(it.parent) }

            val matching = DriveSearchMatcher(text, options, after)
            val matchedIds = hashSetOf<String>()
            var reportedCount = 0
            var lastReport = 0L
            while (true) {
                val parent = directories.takeNext() ?: break
                ensureActive()
                val rows = origin.takeIf { parent == search.origin.id } ?: memory[Directory(owner, parent, false)]
                if (rows != null) {
                    for (file in rows) {
                        ensureActive()
                        if (file.folder) directories.enqueue(file.id)
                        if (file.name.contains(text, ignoreCase = true) && matchedIds.add(file.id)) matching.accept(file)
                    }
                } else if (owner != null) {
                    val cached = listingCache.searchDirectory(owner, parent, text) { ensureActive() }
                        ?: readSavedDriveDirectory(owner,parent)?.let { rows ->
                            CachedSearchDirectory(rows.filter(CloudFile::folder).map(CloudFile::id),
                                rows.filter { it.name.contains(text,ignoreCase = true) })
                        } ?: continue
                    cached.folders.forEach(directories::enqueue)
                    for (file in cached.matches) if (matchedIds.add(file.id)) matching.accept(file)
                }
                val now = SystemClock.elapsedRealtime()
                if (matchedIds.size != reportedCount && (reportedCount == 0 || now - lastReport >= 100L)) {
                    val snapshot = matching.matches()
                    withContext(Dispatchers.Main) { publish(snapshot) }
                    reportedCount = matchedIds.size
                    lastReport = now
                }
            }
            if (reportedCount == 0 || reportedCount != matchedIds.size) {
                val snapshot = matching.matches()
                withContext(Dispatchers.Main) { publish(snapshot) }
            }
        }
    }

    private suspend fun readDriveSearchCache(owner: String?, text: String, options: DrivePresentation,
        after: CloudFile?): DriveSearchCachedMatches? =
        if (owner == null) null else withContext(Dispatchers.IO) {
            driveSearchCache.read(owner, text, options, after) { ensureActive() }
        }

    fun driveActivityOwner(): String? =
        if (signedIn && !signingOut) transferHistory.verifiedAccountScope() else null

    suspend fun readDriveSpace(parent: String, view: DriveSpaceView, snapshot: String?, offset: Int): DriveSpacePage? {
        val owner = driveActivityOwner() ?: return null
        val stamp = accountSession()
        val generation = sessionGeneration
        val result = withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
            api.boundTo(stamp).readDriveSpace(parent, view, snapshot, offset)
        }
        return result.takeIf { generation == sessionGeneration && owner == driveActivityOwner() }
    }

    fun openSpaceLocation(parent: String, reveal: String? = null) {
        val origin = location
        work(appString(R.string.search_locating_folder), action = {
            resolveFolderRoute(parent)
        }) { route ->
            if (location === origin) {
                val target = route.folders.fold(home) { previous, folder ->
                    WorkspaceLocation(Page.Files, folder, parent = previous)
                }
                navigate(target.copy(returnTo = origin))
                if (reveal != null) fileReveal = FileReveal(reveal)
            }
        }
    }

    internal fun revealDriveTreeItem(origin: WorkspaceLocation, parentPath: List<Folder>, itemId: String) {
        if (location !== origin || page != Page.Files || origin.search != null) return
        if (parentPath.isEmpty()) {
            clearSelection()
            if (query.isNotEmpty()) editQuery("")
        } else {
            val parent = parentPath.fold(origin) { previous, folder ->
                WorkspaceLocation(Page.Files, folder, parent = previous)
            }
            navigate(parent)
        }
        fileReveal = FileReveal(itemId)
    }

    internal fun clearFileReveal(expected: FileReveal) {
        if (fileReveal === expected) fileReveal = null
    }

    suspend fun readDriveActivity(firstDay: DayOfWeek, zone: ZoneId): DriveActivity? {
        val owner = driveActivityOwner() ?: return null
        val stamp = accountSession()
        val generation = sessionGeneration
        val revision = DriveSearchCache.cleared.value
        val activity = DriveActivityReader(api.boundTo(stamp), listingCache, driveSearchCache)
            .read(owner, LocalDate.now(zone), firstDay, zone)
        return activity.takeIf {
            generation == sessionGeneration && revision == DriveSearchCache.cleared.value && owner == driveActivityOwner()
        }
    }

    private fun requestDriveSearch(owner: String?): Deferred<DriveSearchRead> {
        driveSearchRead?.takeIf { it.isActive }?.let { return it }
        val generation = sessionGeneration
        val revision = DriveSearchCache.cleared.value
        return viewModelScope.async(Dispatchers.IO + AccountSessions.bind(accountSession())) {
            // API 1 exposes the native wildcard only as one blocking request. Moving away
            // cancels the screen's wait. A finished read may still warm the same account's cache.
            val response = api.call("files", "parent" to "*") as? JSONArray ?: error(appString(R.string.search_update_failed))
            ensureActive()
            val time = System.currentTimeMillis()
            val saved = owner != null && transferHistory.withOwner {
                owner == transferHistory.verifiedAccountScope() && driveSearchCache.write(owner, response, time, revision) { ensureActive() }
            }
            val rows = if (saved) null else response
            val update = DriveSearchRead(owner, time, rows)
            withContext(Dispatchers.Main) {
                if (!signedIn || signingOut || generation != sessionGeneration || revision != DriveSearchCache.cleared.value ||
                    owner != transferHistory.verifiedAccountScope()) throw CancellationException()
                driveSearchNeedsRefresh = false
                driveSearchFailure = null
                val inSearch = generateSequence(location) { it.parent }.any { it.search != null }
                driveSearchMemory = update.takeIf { rows != null && (inSearch || rows.length() <= 4_000) }
            }
            update
        }.also { request ->
            driveSearchRead = request
            request.invokeOnCompletion {
                viewModelScope.launch { if (driveSearchRead === request) driveSearchRead = null }
            }
        }
    }

    private fun publishSearch(matches: DriveSearchMatches, complete: Boolean, cached: Boolean = false,
        updating: Boolean = false, failure: String? = null, sessionOnly: Boolean = false) {
        entries = matches.files
        searchStatus = DriveSearchStatus(matches.count, complete, cached, updating, failure,
            location.search?.cursors?.size ?: 0, matches.hasNext, sessionOnly)
    }

    private fun readSavedDriveDirectory(owner: String, parent: String, preferIndex: Boolean = false): List<CloudFile>? {
        fun indexed() = try {
            if (api.supportsCachedDriveListing) api.cachedDriveListing(parent) else null
        } catch (_: CloudError) {
            null
        }
        val saved = if ((preferIndex || api.supportsMediaIndex) && api.supportsCachedDriveListing) {
            listingCache.readAfterIndex(owner, parent) ?: indexed() ?: listingCache.read(owner, parent)
        }
            else listingCache.read(owner, parent) ?: indexed()
        return saved.takeIf { owner == transferHistory.verifiedAccountScope() }
    }

    private suspend fun refreshDriveDirectory(parent: String, freshStats: Boolean) = coroutineScope {
        val owner = transferHistory.verifiedAccountScope()
        val directory = Directory(owner, parent, false)
        val ticket = listingCache.beginRead()
        if (displayedDirectory != directory) {
            recentDirectories.get(directory)?.let { snapshot ->
                entries = if (canScanFolders || snapshot.none { it.folderStats != null }) snapshot
                    else snapshot.map { if (it.folderStats == null) it else it.copy(folderStats = null) }
                displayedDirectory = directory
                recordFolderVisit()
            }
        }
        // Disk and network race. Once the server replies, a slower local read cannot replace it.
        val diskRead = if (displayedDirectory == null && owner != null) launch {
            val saved = withContext(Dispatchers.IO) { readSavedDriveDirectory(owner, parent) } ?: return@launch
            if (owner != transferHistory.verifiedAccountScope()) return@launch
            entries = if (canScanFolders) withKnownStats(saved) else saved
            displayedDirectory = directory
            recordFolderVisit()
            val folders = saved.filter(CloudFile::folder).map(CloudFile::id)
            if (canScanFolders && folders.isNotEmpty() && api.supportsFolderIndex) {
                val totals = try { cachedStats(folders) } catch (_: CloudError) { null }
                if (totals != null && canScanFolders && owner == transferHistory.verifiedAccountScope()) {
                    visibleIndexStats = totals
                    entries = withKnownStats(saved)
                }
            }
        } else null
        val files = try {
            withContext(Dispatchers.IO) { readWithRetry("files", "parent" to parent).files() }
        } catch (error: CloudError) {
            // Offline refresh can fail before the local read completes. Keep the last usable listing.
            if (error.code != "auth") diskRead?.join()
            throw error
        }
        diskRead?.cancel()
        currentCoroutineContext().ensureActive()
        if (owner != transferHistory.verifiedAccountScope()) return@coroutineScope
        val persist = owner?.let {
            // Keep the snapshot even if the user immediately opens an item and cancels this refresh.
            viewModelScope.launch(Dispatchers.IO) {
                listingCache.write(owner, parent, files, ticket)
                // A quick Back can reattach the parent before this write finishes.
                if (parent.isNotEmpty()) withContext(Dispatchers.Main.immediate) {
                    if (owner == driveActivityOwner() && page == Page.Files && folder.id != parent &&
                        entries.any { it.folder && it.id == parent }) coverRevision++
                }
            }
        }
        displayedDirectory = directory
        recordFolderVisit()
        displayDriveListing(files, freshStats)
        persist?.join()
        Unit
    }

    private suspend fun displayDriveListing(listing: List<CloudFile>, fresh: Boolean) {
        val ids = listing.filter(CloudFile::folder).map(CloudFile::id)
        if (!canScanFolders || ids.isEmpty()) {
            entries = listing
            return
        }
        // File names are usable immediately, including when the local statistics index is busy.
        visibleIndexStats = entries.mapNotNull { file ->
            (file.folderStats as? FolderStats.Complete)?.let { file.id to it }
        }.toMap()
        entries = withKnownStats(listing)
        val indexed = api.supportsFolderIndex
        val syncBeforeRead = lastIndexSync
        val snapshot = if (indexed) cachedStats(ids) else null
        val cached = if (indexed && lastIndexSync != syncBeforeRead) cachedStats(ids) else snapshot
        if (!canScanFolders) {
            entries = listing
            return
        }
        // Replace provisional totals with the latest committed statistics, including zero-byte folders.
        visibleIndexStats = cached.orEmpty()
        entries = withKnownStats(listing)
        if (cached == null) {
            folderStatsJob = viewModelScope.launch(AccountSessions.bind(accountSession())) { scanMissingFolders(fresh && !indexed) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!fresh && indexSync?.isActive != true) {
            val failure = lastIndexFailure
            if (failure != null && now - failure.at < INDEX_CHECK_INTERVAL_MS) {
                if (failure.allowsScopedReads) folderStatsJob = viewModelScope.launch(AccountSessions.bind(accountSession())) { scanMissingFolders(false) }
                else failPendingStats()
                return
            }
            if (lastIndexSync?.let { now - it < INDEX_CHECK_INTERVAL_MS } == true) {
                folderStatsJob = viewModelScope.launch(AccountSessions.bind(accountSession())) { scanMissingFolders(false) }
                return
            }
        }
        val generation = loadGeneration
        syncingFolderIndex = true
        folderStatsJob = viewModelScope.launch(AccountSessions.bind(accountSession())) {
            try {
                synchronizeIndex().await()
                val updated = cachedStats(ids)
                if (updated != null) {
                    visibleIndexStats = updated
                    entries = withKnownStats(entries)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (loadGeneration != generation) return@launch
                if (error is CloudError && error.code == "auth") {
                    expireSession(error.message)
                    return@launch
                }
                if (fresh) notice = appString(R.string.model_stats_sync_failed)
                // A failed network sync cannot be repaired by sending one more request per child.
                if (!error.allowsScopedReads()) {
                    failPendingStats()
                    return@launch
                }
            } finally {
                if (generation == loadGeneration) syncingFolderIndex = false
            }
            // Some shared folders, or servers without an index watermark, require scoped reads.
            scanMissingFolders(fresh = false)
        }
    }

    private fun withKnownStats(listing: List<CloudFile>) = listing.map {
        if (it.folder) it.copy(folderStats = visibleIndexStats[it.id] ?: scopedStats[it.id]?.value ?: FolderStats.Pending) else it
    }

    fun reloadCachedFolderStats() {
        coverRevision++
        if (!signedIn || !canScanFolders || !api.supportsFolderIndex) return
        val generation = loadGeneration
        viewModelScope.launch(AccountSessions.bind(accountSession())) {
            if (loading) observe { loading }.first { !it }
            if (loadGeneration != generation || !signedIn || !canScanFolders) return@launch
            val ids = entries.filter(CloudFile::folder).map(CloudFile::id)
            if (ids.isEmpty()) return@launch
            val cached = try { cachedStats(ids) } catch (error: CloudError) {
                if (loadGeneration == generation && signedIn && error.code == "auth") expireSession(error.message)
                return@launch
            } ?: return@launch
            if (loadGeneration != generation || !signedIn || !canScanFolders) return@launch
            visibleIndexStats = cached
            entries = entries.map { file -> cached[file.id]?.let { file.copy(folderStats = it) } ?: file }
        }
    }

    private suspend fun cachedStats(ids: List<String>): Map<String, FolderStats.Complete>? = try {
        withContext(Dispatchers.IO) {
            val values = api.call("folder_stats_cached", "ids" to ids) as JSONObject
            buildMap {
                for (id in ids) values.optJSONObject(id)?.let { put(id, FolderStats.Complete.from(it)) }
            }
        }
    } catch (error: Exception) {
        if (error is CancellationException || (error is CloudError && error.code == "auth")) throw error
        null // An older saved session may have no stable account ID for a persistent index.
    }

    private fun Exception.allowsScopedReads(): Boolean =
        this is CloudError && (code == "request" || code == "index_unavailable")

    private fun synchronizeIndex(): Deferred<Unit> {
        indexSync?.takeIf { it.isActive }?.let { return it }
        val token = UUID.randomUUID().toString()
        api.call("folder_stats_begin", "scan" to token, "root" to (page == Page.Files && folder.id.isEmpty()))
        indexToken = token
        val owner = driveActivityOwner()
        // Owned by the account, not the view. Navigating cancels only the awaiting coroutine.
        return viewModelScope.async(AccountSessions.bind(accountSession())) {
            try {
                withContext(sharedFolderStatsDispatcher) {
                    api.syncDriveIndex(listingCache, owner, token, reportUnavailable = api.supportsDriveSearch)
                }
                currentCoroutineContext().ensureActive()
                if (indexToken != token || owner != driveActivityOwner()) throw CancellationException()
                lastIndexSync = SystemClock.elapsedRealtime()
                lastIndexFailure = null
                coverRevision += 1
            } catch (error: Exception) {
                if (error !is CancellationException && indexToken == token) {
                    lastIndexFailure = IndexFailure(SystemClock.elapsedRealtime(), error.allowsScopedReads())
                }
                throw error
            } finally {
                if (indexToken == token) {
                    indexToken = null
                    runCatching { api.call("folder_stats_cancel", "scan" to token) }
                }
            }
        }.also { indexSync = it }
    }

    private fun invalidateIndexSync() {
        discardSearchCatalog()
        driveSearchRead?.cancel()
        driveSearchNeedsRefresh = true
        indexToken?.let { token -> runCatching { api.call("folder_stats_cancel", "scan" to token) } }
        indexToken = null
        indexSync?.cancel()
        indexSync = null
        checkingLibraryIndex = false
        lastIndexSync = null
        lastIndexFailure = null
        scopedStats.clear()
    }

    private fun failPendingStats() {
        entries = entries.map { if (it.folderStats == FolderStats.Pending) it.copy(folderStats = FolderStats.Failed) else it }
    }

    private suspend fun scanMissingFolders(fresh: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val folders = entries.filter { it.folder && it.id !in visibleIndexStats && (scopedStats[it.id]?.freshUntil ?: 0) <= now }
        if (folders.isEmpty()) return
        val token = UUID.randomUUID().toString()
        val generation = loadGeneration
        // Registration and cancellation only touch the native token table, never the network.
        try {
            api.call("folder_stats_begin", "scan" to token, "root" to (page == Page.Files && folder.id.isEmpty()),
                "fresh" to fresh)
        } catch (_: Exception) {
            failPendingStats()
            return
        }
        scanToken = token
        // A cached folder can finish in a fraction of a frame. Publish a group together so
        // a large directory is not copied, sorted and rebound for every individual result.
        val pending = mutableMapOf<String, FolderStats>()
        var publish: Job? = null
        fun flush() {
            if (pending.isEmpty() || scanToken != token || generation != loadGeneration) return
            val source = entries
            val replacement = mutableMapOf<String, CloudFile>()
            val updated = source.map { entry ->
                val result = pending[entry.id]
                if (result == null || entry.id in visibleIndexStats || entry.folderStats == result ||
                    result !is FolderStats.Complete && entry.folderStats is FolderStats.Complete) entry
                else entry.copy(folderStats = result).also { replacement[entry.id] = it }
            }
            pending.clear()
            if (replacement.isEmpty()) return
            // Name, date and type sorting and the text filter do not depend on folder totals.
            visibleCache?.takeIf { it.source === source && it.sort != FileSort.Size && it.sort != FileSort.ContentModified }
                ?.let { cached ->
                    visibleCache = cached.copy(source = updated, result = cached.result.map { replacement[it.id] ?: it })
                }
            entries = updated
        }
        if (folders.any { it.folderStats is FolderStats.Complete }) syncingFolderIndex = true
        try {
            for (file in folders) {
                if (file.id in visibleIndexStats) continue
                val stats = try {
                    withContext(sharedFolderStatsDispatcher) {
                        val value = api.call("folder_stats", "id" to file.id, "scan" to token) as JSONObject
                        FolderStats.Complete.from(value)
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (loadGeneration != generation || scanToken != token) return
                    if (error is CloudError && error.code == "auth") {
                        expireSession(error.message)
                        return
                    }
                    FolderStats.Failed
                }
                if (scanToken != token) return
                if (file.id in visibleIndexStats) continue
                if (stats is FolderStats.Complete) {
                    scopedStats[file.id] = ScopedStats(stats, SystemClock.elapsedRealtime() + INDEX_CHECK_INTERVAL_MS)
                }
                pending[file.id] = stats
                if (publish == null) publish = viewModelScope.launch {
                    delay(100)
                    publish = null
                    flush()
                }
            }
        } finally {
            publish?.cancel()
            flush()
            if (scanToken == token) releaseScan(token)
            if (generation == loadGeneration) syncingFolderIndex = false
        }
    }

    private fun releaseScan(token: String) {
        scanToken = null
        runCatching { api.call("folder_stats_cancel", "scan" to token) }
    }

    private fun stopFolderStats() {
        visibleIndexStats = emptyMap()
        syncingFolderIndex = false
        scanToken?.let(::releaseScan)
        folderStatsJob?.cancel()
        folderStatsJob = null
    }

    suspend fun readSharedPreview(share: ShareBrowser, fileId: String): JSONObject? =
        (readWithRetry("share_preview", "share" to share.id, "token" to share.token, "id" to fileId) as? JSONObject)
            ?.takeIf { it.stringOrNull("id") == fileId }

    private val shareFollowLock = kotlinx.coroutines.sync.Mutex()
    private var activeShareCheck: FollowedShare? = null
    private val shareFollowsBeingRemoved = mutableSetOf<String>()

    fun currentFollowShare(): FollowShareRoute? {
        val share = shareBrowser ?: return null
        val input = share.input ?: return null
        if (page != Page.SharedFiles || !supportsShareBrowsing || playbackAccess() == null || loading) return null
        val path = generateSequence(location) { it.parent }
            .takeWhile { it.share === share }.mapNotNull { it.folder }.toList().asReversed()
        return runCatching { FollowShareRoute(shareForFollow(input), path) }.getOrNull()
    }

    suspend fun followedShareRows(access: PlaybackAccess): List<FollowedShare> {
        if (!canReadFollowedShares(access)) throw CancellationException()
        return withVerifiedAccountData { FollowedShares(getApplication()).list(it) }
            .takeIf { canReadFollowedShares(access) } ?: throw CancellationException()
    }

    private fun canReadFollowedShares(access: PlaybackAccess) =
        access == playbackAccess() && getApplication<Application>().appPrivacy?.state?.value?.locked != true

    fun addFollowedShare(route: FollowShareRoute, access: PlaybackAccess) {
        if (!canReadFollowedShares(access) || route != currentFollowShare()) return
        work(appString(R.string.follow_share_title), action = {
            withVerifiedAccountData { owner ->
                check(FollowedShares(getApplication()).follow(owner, route)) { appString(R.string.follow_share_limit) }
            }
            rescheduleLibrary()
        }) { notice = appString(R.string.follow_share_added) }
    }

    fun removeFollowedShare(route: FollowShareRoute, access: PlaybackAccess, complete: () -> Unit) {
        if (!canReadFollowedShares(access) || busy != null) return
        if (activeShareCheck?.route?.key == route.key) activeShareCheck = null
        shareFollowsBeingRemoved.add(route.key)
        work(appString(R.string.follow_share_remove), action = {
            try {
                withVerifiedAccountData { FollowedShares(getApplication()).remove(it, route.key) }
                val app = getApplication<DroidApplication>()
                LibraryFollowJob.clearShare(app, access.owner, route.key)
                rescheduleLibrary()
            } finally {
                shareFollowsBeingRemoved.remove(route.key)
            }
        }) { if (canReadFollowedShares(access)) complete() }
    }

    private fun followShareReader(access: PlaybackAccess): suspend (String, List<Pair<String, Any?>>) -> Any? {
        val privacy = getApplication<Application>().appPrivacy
        val epoch = privacy?.accessEpoch
        return { action, arguments ->
            if (!canReadFollowedShares(access) || privacy?.accessEpoch != epoch) throw CancellationException()
            val value = withContext(AccountSessions.bind(access.stamp)) { readWithRetry(action, *arguments.toTypedArray()) }
            if (!canReadFollowedShares(access) || privacy?.accessEpoch != epoch) throw CancellationException()
            value
        }
    }

    fun openFollowedShare(item: FollowedShare, access: PlaybackAccess) {
        if (!canReadFollowedShares(access)) return
        val origin = location
        work(appString(R.string.model_opening_share), action = {
            val latest = followedShareRows(access).firstOrNull { it.revision == item.revision } ?: throw CancellationException()
            try {
                readFollowSharePath(latest.route, followShareReader(access))
            } catch (_: FollowShareUnavailable) {
                error(appString(R.string.follow_share_unavailable))
            } catch (_: FollowShareIncomplete) {
                error(appString(R.string.follow_share_incomplete))
            }
        }) { checked ->
            if (canReadFollowedShares(access) && location == origin) {
                val route = checked.levels.fold(origin) { parent, (folder, _) ->
                    WorkspaceLocation(Page.SharedFiles, folder, checked.browser, parent = parent)
                }
                enterShare(route, checked.files)
            }
        }
    }

    suspend fun scanFollowedShares(owner: String) {
        val access = playbackAccess()?.takeIf { it.owner == owner && canReadFollowedShares(it) } ?: return
        if (!supportsShareBrowsing || !shareFollowLock.tryLock()) return
        try {
            val app = getApplication<Application>()
            val privacy = app.appPrivacy
            val epoch = privacy?.accessEpoch
            val store = FollowedShares(app)
            fun current() = canReadFollowedShares(access) && privacy?.accessEpoch == epoch
            val load = followShareReader(access)
            for (item in followedShareRows(access)) {
                if (!current()) return
                val stillFollowed = withVerifiedAccountData { scope -> store.list(scope).any { it.revision == item.revision } }
                if (!stillFollowed || item.route.key in shareFollowsBeingRemoved || !current()) continue
                activeShareCheck = item
                val (status, snapshot) = try {
                    FollowShareStatus.Current to snapshotFollowShare(item.route) { operation, arguments ->
                        if (activeShareCheck !== item) throw FollowShareIncomplete()
                        load(operation, arguments)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: CloudError) {
                    when (error.code) {
                        "auth", "owner_changed", "owner_unavailable" -> return
                        "share" -> FollowShareStatus.Unavailable to null
                        else -> FollowShareStatus.Incomplete to null
                    }
                } catch (_: FollowShareUnavailable) {
                    FollowShareStatus.Unavailable to null
                } catch (_: Exception) {
                    FollowShareStatus.Incomplete to null
                }
                if (!current()) return
                if (activeShareCheck !== item) continue
                val coroutine = currentCoroutineContext()
                val update = withVerifiedAccountData {
                    coroutine.ensureActive()
                    if (privacy?.state?.value?.locked == true || privacy?.accessEpoch != epoch) null
                    else store.apply(it, item, status, snapshot)
                }
                if (update != null && current()) {
                    val subscribed = withVerifiedAccountData { store.list(it).any { row -> row.revision == update.revision } }
                    if (subscribed && current() && activeShareCheck === item) LibraryFollowJob.postShare(getApplication<DroidApplication>(), owner, update)
                }
            }
        } finally {
            activeShareCheck = null
            shareFollowLock.unlock()
        }
    }

    fun openShare(url: String, code: String) {
        val origin = location
        command(
            appString(R.string.model_opening_share), "share_open", "url" to url, "code" to code, refresh = false,
        ) { response ->
            val value = response as JSONObject
            val input = ShareInput(url, code.takeIf(String::isNotBlank))
            val share = ShareBrowser(value.getString("share"), value.getString("token"), input)
            enterShare(WorkspaceLocation(Page.SharedFiles, share = share, parent = origin), value.optJSONArray("files").files())
        }
    }

    private fun enterShare(route: WorkspaceLocation, files: List<CloudFile>) {
        loadJob?.cancel()
        loadGeneration++
        displayedDirectory?.let { recentDirectories.put(it, entries) }
        clearContent()
        location = route
        loading = false
        loadError = null
        entries = files
    }

    private fun favoritesAfterCommand(operation: String, arguments: Map<String, Any?>, confirmed: Boolean) {
        if (operation !in setOf("star", "unstar", "rename", "remove", "restore", "destroy", "empty_trash") &&
            !(operation == "delete_tasks" && arguments["delete_files"] == true)) return
        val ids = (arguments["ids"] as? List<*>)?.toSet().orEmpty()
        val name = arguments["name"] as? String
        val owner = transferHistory.verifiedAccountScope()
        if (owner != favoritesOwner) {
            resetDrawerFavorites()
            favoritesOwner = owner
        }
        val added = if (operation == "star") entries.filter { it.id in ids }.map { it.copy(starred = true) } else emptyList()
        fun update(rows: List<CloudFile>): List<CloudFile>? = if (!confirmed) null else when (operation) {
            "star" -> (rows + added).distinctBy { it.id }
            "unstar", "remove", "destroy" -> rows.filterNot { it.id in ids }
            "rename" -> rows.map {
                if (it.id == arguments["id"] && name != null) it.copy(name = name) else it
            }
            else -> null
        }
        val snapshot = if (drawerFavoritesLoaded) update(drawerFavorites) else null
        favoritesRevision++
        favoritesRequest?.cancel()
        favoritesRequest = null
        favoritesReadAt = null
        drawerFavoritesLoading = false
        drawerFavoritesError = null
        if (snapshot != null) publishFavorites(snapshot)
        if (owner == null) return
        val ticket = listingCache.beginRead()
        val pending = favoritesCacheWrite
        val needsPrevious = !drawerFavoritesLoaded && confirmed
        favoritesCacheWrite = viewModelScope.launch(Dispatchers.IO) {
            pending?.join()
            val updated = if (needsPrevious) listingCache.read(owner, "", favorites = true)?.let(::update) else snapshot
            listingCache.write(owner, "", updated, ticket, favorites = true)
        }
    }

    fun command(
        label: String,
        operation: String,
        vararg args: Pair<String, Any?>,
        done: String? = null,
        refresh: Boolean = true,
        complete: (Any?) -> Unit = {},
    ) = work(label, {
        try {
            io(operation, *args)
        } catch (error: CloudError) {
            if (error.code == "pending") favoritesAfterCommand(operation, args.toMap(), confirmed = false)
            throw error
        }
    }, complete = { value ->
        favoritesAfterCommand(operation, args.toMap(), confirmed = true)
        if (operation == "remove" || operation == "destroy") {
            val ids = (args.toMap()["ids"] as? List<*>)?.filterIsInstance<String>().orEmpty().toSet()
            if (ids.isNotEmpty()) updateFolderHistory { owner -> folderShortcuts.prune(owner, ids) }
        }
        complete(value)
        if (refresh) {
            invalidateIndexSync()
            clearSelection()
            refresh()
        }
        if (done != null) notice = done
    })

    fun upload(uris: List<Uri>, destination: Folder) = prepareUpload(uris, false, destination,
        if (uris.size == 1) appString(R.string.model_upload_files) else appString(R.string.model_file_count, uris.size))

    fun uploadShared(files: List<IncomingFiles.File>, destination: Folder, session: TransferSession) {
        if (session != transferSession() || driveActivityOwner() != session.accountScope) return
        val context = getApplication<Application>()
        val privacy = context.appPrivacy
        val epoch = privacy?.accessEpoch
        val uris = files.map { it.uri }
        prepareUpload(uris, false, destination, appString(R.string.upload_share_title), share = files) {
            if (privacy?.state?.value?.locked == true || privacy?.accessEpoch != epoch ||
                !uris.all { IncomingFiles.granted(context, it) }) throw UploadSourceUnavailable()
        }
    }

    private fun prepareUpload(
        uris: List<Uri>, tree: Boolean, destination: Folder, title: String,
        share: List<IncomingFiles.File>? = null, guard: () -> Unit = {},
    ) {
        if (uris.isEmpty()) return
        val owner = transferHistory.verifiedAccountScope()
        if (owner == null) {
            if (tree) runTransfer(TaskTab.Upload, title, useFirstFilename = true) { control, report ->
                transfer.uploadTree(uris.single(), destination, control, report)
            } else runTransfer(TaskTab.Upload, title, total = uris.size, useFirstFilename = uris.size == 1,
                previewUri = uris.singleOrNull()) { control, report -> transfer.upload(uris, destination, control, report) }
            return
        }
        work(title, action = {
            val coroutine = currentCoroutineContext()
            withVerifiedAccountData {
                check(it == owner)
                guard()
                if (share != null && IncomingFiles.read(getApplication(), IncomingFiles.Selection(uris)) != share) {
                    throw UploadSourceChanged()
                }
                transfer.prepareUpload(owner, uris, tree, destination, title, coroutine::ensureActive, persistSources = share == null)
            }
        }) { plan ->
            runTransfer(TaskTab.Upload, title, total = plan.fileCount, useFirstFilename = plan.fileCount == 1,
                pendingUpload = plan, previewUri = uris.singleOrNull()?.takeUnless { tree },
                abandon = { keep -> if (!keep) transfer.durableUploads.remove(plan) }
            ) { control, report -> transfer.upload(plan, control, report, guard) }
        }
    }

    fun uploadTree(uri: Uri, target: Folder) =
        prepareUpload(listOf(uri), true, target, appString(R.string.model_upload_folder))

    private val backupLock = kotlinx.coroutines.sync.Mutex()

    suspend fun runScheduledBackup(policy: BackupPolicy, session: TransferSession, allowed: () -> Unit): BackupReport {
        if (!backupLock.tryLock()) return BackupReport(BackupResult.Waiting)
        try {
            val tree = policy.tree ?: return BackupReport(BackupResult.NoAccess)
            val target = policy.target ?: return BackupReport(BackupResult.NoAccess)
            val owner = session.accountScope
            val stamp = accountSession()
            fun stillAllowed() {
                allowed()
                if (!isCurrentAccount(stamp)) throw TransferOwnerChanged()
            }
            if (session != transferSession() || driveActivityOwner() != owner) return BackupReport(BackupResult.Account)
            val coroutine = currentCoroutineContext()
            val scan = withVerifiedAccountData {
                val plans = transfer.durableUploads.list(owner).filter { it.backup && it.destination.id == target.id }
                var checked = 0L
                scanBackup(getApplication(), tree, plans) {
                    coroutine.ensureActive()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - checked > 250L) {
                        stillAllowed()
                        checked = now
                    }
                }
            }
            var report = BackupReport(BackupResult.Scanned, skipped = scan.skipped, deferred = scan.deferred)
            val names = scan.entries.groupingBy { it.name.lowercase(java.util.Locale.ROOT) }.eachCount()
            for (entry in scan.entries) {
                if (session != transferSession()) return report.copy(reason = BackupResult.Account)
                stillAllowed()
                if (report.sent >= 10) {
                    report = report.copy(deferred = report.deferred + 1)
                    continue
                }
                if (names.getValue(entry.name.lowercase(java.util.Locale.ROOT)) > 1) {
                    report = report.copy(conflicts = report.conflicts + 1)
                    continue
                }
                when (val reservation = withVerifiedAccountData { active ->
                    check(active == owner)
                    transfer.durableUploads.reserveBackup(owner, tree, target, entry)
                }) {
                    BackupReservation.Same -> report = report.copy(unchanged = report.unchanged + 1)
                    BackupReservation.Review -> report = report.copy(review = report.review + 1)
                    BackupReservation.Full -> report = report.copy(deferred = report.deferred + 1)
                    is BackupReservation.Ready -> {
                        // Check again for each send. A similarly named remote file is not an upload receipt.
                        val route = reviewFolderTarget(target.id, emptySet())
                        if (route.id != target.id) return report.copy(reason = BackupResult.Failed)
                        if (readDriveFolder(target.id).any { it.name.equals(entry.name, ignoreCase = true) }) {
                            report = report.copy(conflicts = report.conflicts + 1)
                            continue
                        }
                        stillAllowed()
                        if (session != transferSession()) return report.copy(reason = BackupResult.Account)
                        val plan = reservation.plan
                        val id = runTransfer(TaskTab.Upload, plan.title, total = 1, pendingUpload = plan) { control, update ->
                            transfer.upload(plan, control, update, ::stillAllowed)
                        }
                        if (id == null) return report.copy(reason = BackupResult.Waiting)
                        var finished = false
                        val terminal = try {
                            observe { localTransfers.firstOrNull { it.id == id }?.status }
                                .first { it == null || it !in setOf(TransferStatus.Queued, TransferStatus.Running, TransferStatus.Cancelling) }
                                .also { finished = true }
                        } finally {
                            if (!finished) cancelTransfer(id)
                        }
                        if (terminal == TransferStatus.Completed) report = report.copy(sent = report.sent + 1)
                        else {
                            val pending = withVerifiedAccountData {
                                transfer.durableUploads.list(owner).any { it.id == id && it.waitingReview }
                            }
                            report = if (pending) report.copy(review = report.review + 1) else report.copy(skipped = report.skipped + 1)
                            stillAllowed()
                        }
                    }
                }
            }
            return report
        } finally {
            backupLock.unlock()
        }
    }

    fun export(file: CloudFile, uri: Uri) = queueDownload(listOf(file), uri, tree = false)

    fun transferAccountScope(): String? =
        accountSession()?.account?.dataScope?.takeIf { signedIn }

    fun transferSession(): TransferSession? = transferAccountScope()
        ?.takeIf { signedIn && !signingOut }
        ?.let { TransferSession(it, accountSession()?.generation ?: "$transferInstance:$sessionGeneration") }

    private fun transferRecord(key: TransferKey, session: TransferSession): LocalTransfer? {
        if (session != transferSession() || key.accountScope != session.accountScope) return null
        return localTransfers.firstOrNull { it.tab == key.tab && it.id == key.id }
    }

    fun controlTransfer(key: TransferKey, session: TransferSession, action: TransferAction): Boolean {
        val record = transferRecord(key, session) ?: return false
        if (!record.allows(action) || record.id !in transferQueue) return false
        when (action) {
            TransferAction.Pause -> pauseTransfer(record.id)
            TransferAction.Resume, TransferAction.Retry -> resumeTransfer(record.id)
            TransferAction.Cancel -> cancelTransfer(record.id)
            TransferAction.Prioritize -> prioritizeTransfer(record.id)
        }
        return true
    }

    fun controlFromTransferNotice(command: TransferNoticeCommand): Boolean {
        val record = transferRecord(command.key, command.session) ?: return false
        if (!command.matches(record)) return false
        return controlTransfer(command.key, command.session, command.action)
    }

    // Playback yields its own account's local downloads. Releasing this hold resumes only its own pauses.
    fun setPlaybackTransferYield(session: TransferSession, enabled: Boolean): Boolean {
        if (session != transferSession()) return false
        playbackYield = session.takeIf { enabled }
        val active = activeTransfer?.takeIf { (id, _) ->
            localTransfers.any { it.id == id && it.tab == TaskTab.Download && it.status == TransferStatus.Running }
        }
        val rateSupported = active != null && api.supportsDownloadBodyRate
        if (rateSupported) active.second.setDownloadRate(if (enabled) 512 * 1024L else 0)
        if (enabled) {
            localTransfers.filter {
                it.tab == TaskTab.Download && (it.status == TransferStatus.Queued ||
                    (it.status == TransferStatus.Running && !rateSupported))
            }.forEach { pauseTransfer(it.id, TransferPauseReason.Playback) }
        } else {
            localTransfers.filter { it.status == TransferStatus.Paused && it.pauseReason == TransferPauseReason.Playback }
                .forEach { queueTransferAgain(it) }
            startNextTransfer()
        }
        return true
    }

    suspend fun previewDownloadSpace(files: List<CloudFile>, uri: Uri?, tree: Boolean): DownloadSpace =
        withContext(Dispatchers.IO) { transfer.downloadStorage.check(files, uri, tree, workers = if (tree) 2 else 1) }

    fun exportPicked(file: CloudFile, uri: Uri, account: String?) = exportPicked(listOf(file), uri, false, account)

    fun exportPicked(files: List<CloudFile>, uri: Uri, tree: Boolean, account: String?) {
        val session = transferSession()
        if (session == null || account != session.accountScope || files.isEmpty()) {
            notice = appString(R.string.model_account_changed)
            return
        }
        val owner = transferHistory.verifiedAccountScope()
        if (owner == null || owner != account) {
            queueDownload(files, uri, tree)
            return
        }
        val stamp = accountSession()
        viewModelScope.launch {
            var acquired: DurableDownload? = null
            try {
                val space = previewDownloadSpace(files, uri, tree)
                if (session != transferSession()) return@launch
                if (space.insufficient) {
                    notice = appString(R.string.transfer_space_exhausted)
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    acquired = transferHistory.withOwner {
                        if (owner != transferHistory.verifiedAccountScope() || !isCurrentAccount(stamp)) {
                            throw TransferOwnerChanged()
                        }
                        transfer.durableDownloads.create(owner, files, uri, tree)
                    }
                }
                if (session != transferSession()) return@launch
                queueDownload(files, uri, tree, durable = acquired)
                acquired = null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (session == transferSession()) notice = error.message ?: appString(R.string.model_transfer_incomplete)
            } finally {
                acquired?.let { record -> releaseTransfer({ keep -> transfer.durableDownloads.release(record, keep) }) }
            }
        }
    }

    fun restoreTransferAccess(key: TransferKey, uri: Uri, session: TransferSession) {
        val record = transferRecord(key, session) ?: return
        val download = transferQueue[record.id]?.durable ?: return
        if (record.pauseReason != TransferPauseReason.AccessLost) return
        val stamp = accountSession()
        viewModelScope.launch {
            val restored = withContext(Dispatchers.IO) {
                runCatching {
                    transferHistory.withOwner {
                        if (download.owner != transferHistory.verifiedAccountScope() || !isCurrentAccount(stamp)) {
                            throw TransferOwnerChanged()
                        }
                        transfer.durableDownloads.restoreAccess(download, uri)
                    }
                }.getOrDefault(false)
            }
            if (session != transferSession()) return@launch
            if (restored) updateTransfer(record.id) { it.copy(pauseReason = TransferPauseReason.Recovered, failure = null) }
            else notice = appString(R.string.transfer_select_original_folder)
        }
    }

    private fun queueDownload(files: List<CloudFile>, uri: Uri, tree: Boolean, durable: DurableDownload? = null) {
        val sources = files.mapTo(mutableSetOf(), CloudFile::id)
        if (localTransfers.any { it.destination == uri && transferQueue[it.id]?.sources?.let { old -> !tree || old == sources } == true }) {
            durable?.let { releaseTransfer({ keep -> transfer.durableDownloads.release(it, keep) }) }
            notice = appString(R.string.transfer_already_queued)
            return
        }
        val download = transfer.Download(files, uri, tree, durable)
        val preview = files.singleOrNull()?.takeUnless(CloudFile::folder)?.let { file ->
            val source = file.takeIf { it.thumbnail != null }
                ?: entries.firstOrNull { it.id == file.id && !it.folder && it.thumbnail != null }
            source?.let { PreviewFile(it, canRefreshLink = false) }
        }
        runTransfer(TaskTab.Download, files.singleOrNull()?.name ?: appString(R.string.model_item_count, files.size),
            total = download.total, abandon = download::abandon, durable = durable,
            thumbnail = preview, destination = uri, sources = sources, action = download::run)
    }

    private suspend fun restoreDurableUploads(owner: String) {
        val plans = withContext(Dispatchers.IO) {
            transfer.durableUploads.list(owner).mapNotNull { plan ->
                if (plan.backup) null
                else if (plan.done) {
                    transfer.durableUploads.remove(plan)
                    null
                } else plan to transfer.durableUploads.available(plan)
            }
        }
        if (owner != transferHistory.verifiedAccountScope()) return
        val recovered = plans.map { (plan, available) ->
            val canContinue = available && !plan.waitingReview
            if (canContinue) {
                transferQueue[plan.id] = TransferWork(false,
                    abandon = { keep -> if (!keep) transfer.durableUploads.remove(plan) },
                    run = { control, report -> transfer.upload(plan, control, report) },
                    pendingUpload = plan)
            }
            LocalTransfer(plan.id, TaskTab.Upload, plan.title, plan.startedAt,
                TransferProgress(completed = plan.completed, total = plan.fileCount),
                if (canContinue) TransferStatus.Paused else TransferStatus.Interrupted,
                failure = when {
                    plan.waitingReview -> appString(R.string.upload_waiting_receipt)
                    !available -> appString(R.string.upload_source_unavailable)
                    else -> null
                }, canControl = canContinue, pauseReason = TransferPauseReason.Recovered.takeIf { canContinue })
        }
        localTransfers = (recovered + localTransfers).distinctBy(LocalTransfer::id).sortedByDescending(LocalTransfer::startedAt)
        transferHistory.save(localTransfers)
    }

    private suspend fun restoreDurableDownloads() {
        val owner = transferHistory.verifiedAccountScope() ?: return
        restoreDurableUploads(owner)
        val stamp = accountSession()
        var recovered = emptyList<DurableDownloads.Recovered>()
        try {
            withContext(Dispatchers.IO) {
                recovered = runCatching { transferHistory.withOwner { transfer.durableDownloads.recover(owner) } }
                    .getOrDefault(emptyList())
            }
            if (recovered.isEmpty() || owner != transferHistory.verifiedAccountScope() || !isCurrentAccount(stamp)) return
            val history = localTransfers.associateBy(LocalTransfer::id)
            val restored = recovered.map { item ->
                val download = item.transfer
                val resume = item.status == TransferStatus.Paused
                if (resume) {
                    val work = transfer.Download(download.files, download.destination, download.tree, durable = download)
                    transferQueue[download.id] = TransferWork(false, work::abandon, work::run, download,
                        sources = download.files.map(CloudFile::id).toSet())
                }
                val previous = history[download.id]
                val status = if (resume && item.reason == TransferPauseReason.Recovered &&
                    previous?.status == TransferStatus.Failed) TransferStatus.Failed else item.status
                val reason = if (item.reason == TransferPauseReason.Recovered) {
                    previous?.pauseReason?.takeIf { it == TransferPauseReason.User || it == TransferPauseReason.NoSpace } ?: item.reason
                } else item.reason
                LocalTransfer(download.id, TaskTab.Download, download.title, download.startedAt,
                    TransferProgress(if (item.writing) TransferStage.Saving else TransferStage.Downloading,
                        download.files.singleOrNull()?.name, completed = item.completed, total = download.total,
                        bytes = item.bytes, byteTotal = download.files.singleOrNull()?.fileSize
                            ?.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()),
                    status, canControl = resume, pauseReason = reason, destination = download.destination,
                    queueOrder = previous?.queueOrder ?: download.startedAt)
            }
            recovered = emptyList()
            localTransfers = (restored + localTransfers).distinctBy { it.id }.sortedByDescending { it.startedAt }
            transferHistory.save(localTransfers)
        } finally {
            recovered.forEach { item ->
                releaseTransfer({ keep -> transfer.durableDownloads.release(item.transfer, keep) }, keep = true)
            }
        }
    }

    private fun runTransfer(
        tab: TaskTab,
        title: String,
        total: Int? = null,
        useFirstFilename: Boolean = false,
        abandon: ((Boolean) -> Unit)? = null,
        durable: DurableDownload? = null,
        pendingUpload: DurableUpload? = null,
        thumbnail: PreviewFile? = null,
        previewUri: Uri? = null,
        destination: Uri? = null,
        sources: Set<String> = emptySet(),
        action: (TransferControl, (TransferProgress) -> Unit) -> Int,
    ): String? {
        if (!signedIn || signingOut || transferQueue.size >= TransferHistory.LIMIT) {
            releaseTransfer(abandon)
            notice = if (signedIn) appString(R.string.model_transfer_queue_full) else appString(R.string.model_transfer_requires_signin)
            return null
        }
        val yielded = tab == TaskTab.Download && playbackYield != null && playbackYield == transferSession()
        val record = LocalTransfer(durable?.id ?: pendingUpload?.id ?: UUID.randomUUID().toString(), tab, title,
            durable?.startedAt ?: pendingUpload?.startedAt ?: System.currentTimeMillis(),
            TransferProgress(total = total), if (yielded) TransferStatus.Paused else TransferStatus.Queued,
            canControl = pendingUpload?.backup != true, thumbnail = thumbnail, destination = destination,
            pauseReason = TransferPauseReason.Playback.takeIf { yielded })
        transferQueue[record.id] = TransferWork(useFirstFilename, abandon, action, durable, pendingUpload, sources)
        localTransfers = (listOf(record) + localTransfers).filterIndexed { index, item ->
            index < TransferHistory.LIMIT || item.id in transferQueue
        }
        transferHistory.save(localTransfers)
        if (pendingUpload?.backup != true) {
            watchTransfer(tab, record.id)
            selectTaskTab(tab)
        }
        if (tab == TaskTab.Download) clearSelection()
        startNextTransfer()
        if (previewUri != null && showThumbnails) {
            val owner = transferHistory.currentAccountScope()
            val stamp = accountSession()
            viewModelScope.launch {
                val picture = transfer.sourceThumbnail(previewUri) ?: return@launch
                if (signedIn && owner == transferHistory.currentAccountScope() && isCurrentAccount(stamp)) {
                    updateTransfer(record.id) { recent ->
                        if (recent.status in setOf(TransferStatus.Cancelling, TransferStatus.Cancelled, TransferStatus.Interrupted)) {
                            recent
                        } else recent.copy(thumbnailBitmap = picture)
                    }
                }
            }
        }
        return record.id
    }

    fun pauseTransfer(id: String) = pauseTransfer(id, TransferPauseReason.User)

    private fun pauseTransfer(id: String, reason: TransferPauseReason) {
        val record = localTransfers.firstOrNull { it.id == id && it.allows(TransferAction.Pause) } ?: return
        when (record.status) {
            TransferStatus.Queued -> updateTransfer(id) { it.copy(status = TransferStatus.Paused, pauseReason = reason) }
            TransferStatus.Running -> {
                updateTransfer(id) { it.copy(status = TransferStatus.Pausing, pauseReason = reason) }
                activeTransfer?.takeIf { it.first == id }?.second?.stop()
            }
            TransferStatus.Pausing, TransferStatus.Paused -> updateTransfer(id) { it.copy(pauseReason = reason) }
            else -> Unit
        }
    }

    fun pauseDownloads(session: TransferSession) {
        if (session == transferSession()) localTransfers.filter { it.allows(TransferAction.Pause) }.forEach { pauseTransfer(it.id) }
    }

    fun retryFailedDownloads(session: TransferSession) {
        if (session != transferSession()) return
        localTransfers.filter { it.allows(TransferAction.Retry) }.forEach(::queueTransferAgain)
        startNextTransfer()
    }

    fun prioritizeTransfer(id: String) {
        val record = localTransfers.firstOrNull { it.id == id && it.allows(TransferAction.Prioritize) } ?: return
        val first = localTransfers.filter { it.allows(TransferAction.Prioritize) }.minOf(LocalTransfer::queueOrder)
        if (record.queueOrder != first) updateTransfer(id) { it.copy(queueOrder = first - 1) }
    }

    fun resumeTransfer(id: String) {
        val record = localTransfers.firstOrNull { it.id == id && (it.allows(TransferAction.Resume) || it.allows(TransferAction.Retry)) }
            ?: return
        queueTransferAgain(record)
        startNextTransfer()
    }

    private fun queueTransferAgain(record: LocalTransfer) {
        val yielded = record.tab == TaskTab.Download && playbackYield != null && playbackYield == transferSession()
        updateTransfer(record.id) { it.copy(status = if (yielded) TransferStatus.Paused else TransferStatus.Queued,
            pauseReason = TransferPauseReason.Playback.takeIf { yielded }, failure = null) }
        watchTransfer(record.tab, record.id)
    }

    fun cancelTransfer(id: String) {
        val task = transferQueue[id] ?: return
        val durable = task.durable
        if (durable == null) {
            stopTransfer(id, task)
            return
        }
        if (task.cancelPending) return
        task.cancelPending = true
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { transfer.durableDownloads.cancel(durable) } }
            if (transferQueue[id] === task) {
                task.cancelPending = false
                if (saved.isSuccess) stopTransfer(id, task) else notice = appString(R.string.model_cancel_save_failed)
            }
        }
    }

    private fun stopTransfer(id: String, task: TransferWork) {
        val active = activeTransfer
        if (active?.first == id) {
            updateTransfer(id) { it.copy(status = TransferStatus.Cancelling) }
            active.second.stop()
        } else {
            transferQueue.remove(id)
            updateTransfer(id) { it.copy(status = TransferStatus.Cancelled, canControl = false, pauseReason = null) }
            releaseTransfer(task.abandon)
            startNextTransfer()
        }
    }

    private fun startNextTransfer() {
        if (activeTransfer != null || !signedIn || signingOut) return
        val next = localTransfers.asReversed().filter {
            it.status == TransferStatus.Queued && transferQueue[it.id]?.cancelPending == false
        }.minByOrNull(LocalTransfer::queueOrder) ?: return
        val id = next.id
        val work = checkNotNull(transferQueue[id])
        val control = TransferControl(transferHistory, transferAccountScope())
        activeTransfer = id to control
        updateTransfer(id) { it.copy(status = TransferStatus.Running, pauseReason = null) }
        activeTransferJob = viewModelScope.launch(AccountSessions.bind(accountSession())) {
            val updates = MutableStateFlow(next.progress)
            val speed = TransferRate()
            var waitingForName = work.nameFromFirstFile && next.progress.currentFile == null
            fun display(progress: TransferProgress, transform: (LocalTransfer) -> LocalTransfer = { it }) {
                if (transferQueue[id] !== work) return
                updateTransfer(id) { record ->
                    val name = progress.currentFile?.takeIf { waitingForName }
                    if (name != null) waitingForName = false
                    transform(record.copy(title = name ?: record.title, progress = progress, bytesPerSecond = speed.sample(progress, SystemClock.elapsedRealtime())))
                }
            }
            val observer = launch {
                while (isActive) {
                    display(control.sample() ?: updates.value)
                    delay(180)
                }
            }
            var abandon = true
            val upload = next.tab == TaskTab.Upload
            try {
                val completed = withContext(Dispatchers.IO) {
                    val transferContext = currentCoroutineContext()
                    work.run(control) { progress ->
                        transferContext.ensureActive()
                        updates.value = progress
                    }
                }
                display(updates.value.copy(completed = completed, total = completed)) {
                    it.copy(status = TransferStatus.Completed, canControl = false, pauseReason = null)
                }
                if (transferQueue[id] === work && work.pendingUpload?.backup != true) {
                    notice = if (upload) appString(R.string.model_uploaded_count, completed) else appString(R.string.model_downloaded_count, completed)
                }
            } catch (error: Exception) {
                val current = localTransfers.firstOrNull { it.id == id }
                val authRejected = error is CloudError && error.code == "auth"
                val interrupted = error is CancellationException || error is TransferOwnerChanged || authRejected
                if (interrupted && work.durable != null) work.keepCheckpoint = true
                if (work.pendingUpload != null && (error is UploadReceiptUncertain || current?.status != TransferStatus.Cancelling)) {
                    work.keepCheckpoint = true
                }
                val reason = when {
                    error is TransferDestinationUnverified -> TransferPauseReason.DestinationUnverified
                    work.durable?.tree == true && (error is TransferAccessLost || error is SecurityException) -> TransferPauseReason.AccessLost
                    current?.status == TransferStatus.Pausing && current.pauseReason == TransferPauseReason.User -> TransferPauseReason.User
                    !upload && error.isOutOfTransferSpace() -> TransferPauseReason.NoSpace
                    current?.status == TransferStatus.Pausing -> current.pauseReason
                    else -> null
                }
                val status = when {
                    interrupted -> TransferStatus.Interrupted
                    current?.status == TransferStatus.Cancelling -> TransferStatus.Cancelled
                    reason in setOf(TransferPauseReason.AccessLost, TransferPauseReason.DestinationUnverified) -> TransferStatus.Paused
                    current?.status == TransferStatus.Pausing && reason != TransferPauseReason.NoSpace ->
                        if (reason == TransferPauseReason.Playback && playbackYield != transferSession()) TransferStatus.Queued
                        else TransferStatus.Paused
                    else -> TransferStatus.Failed
                }
                abandon = upload || status !in setOf(TransferStatus.Paused, TransferStatus.Failed, TransferStatus.Queued)
                val progress = updates.value
                val observed = current?.progress?.takeIf {
                    it.currentFile == progress.currentFile && it.completed == progress.completed && it.bytes >= progress.bytes
                }
                display(observed ?: progress) {
                    it.copy(status = status, canControl = !abandon,
                        pauseReason = reason.takeIf { status in setOf(TransferStatus.Paused, TransferStatus.Failed) },
                        failure = if (error is UploadReceiptUncertain) appString(R.string.upload_waiting_receipt)
                            else if (reason == TransferPauseReason.NoSpace) appString(R.string.transfer_space_exhausted)
                            else if (upload && error is SecurityException) appString(R.string.upload_source_unavailable)
                            else error.message.takeIf { status == TransferStatus.Failed })
                }
                if (authRejected && transferQueue[id] === work) {
                    expireSession(error.message)
                } else if (error is TransferOwnerChanged && transferQueue[id] === work) {
                    notice = error.message
                } else if (status == TransferStatus.Failed && transferQueue[id] === work && work.pendingUpload?.backup != true) {
                    notice = error.message ?: appString(R.string.model_transfer_incomplete)
                }
                if (error is CancellationException) throw error
            } finally {
                observer.cancel()
                if (abandon || transferQueue[id] !== work) {
                    transferQueue.remove(id)
                    val cleanup = work.abandon
                    if (cleanup != null) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching { cleanup(work.keepCheckpoint) }
                    }
                }
                activeTransfer = null
                activeTransferJob = null
                if (upload) {
                    invalidateIndexSync()
                    if (signedIn && (page == Page.Files || page == Page.Favorites)) refresh()
                }
                startNextTransfer()
            }
        }
    }

    private fun updateTransfer(id: String, transform: (LocalTransfer) -> LocalTransfer) {
        val before = localTransfers.firstOrNull { it.id == id } ?: return
        val changed = transform(before)
        if (before == changed) return
        val boundariesChanged = before.status != changed.status || before.pauseReason != changed.pauseReason ||
            before.canControl != changed.canControl
        val after = if (boundariesChanged) changed.copy(controlRevision = before.controlRevision + 1) else changed
        if (boundariesChanged && (before.status == TransferStatus.Paused || !after.canControl)) {
            TransferService.dismissPaused(getApplication(), id)
        }
        localTransfers = localTransfers.map { if (it.id == id) after else it }
        if (before.status != after.status || before.title != after.title || before.progress.completed != after.progress.completed ||
            before.pauseReason != after.pauseReason || before.queueOrder != after.queueOrder) {
            transferHistory.save(localTransfers)
        }
    }

    private fun discardTransfers(): List<Job> {
        playbackYield = null
        val released = mutableListOf<Job>()
        val active = activeTransfer
        val ids = transferQueue.keys.toList()
        ids.forEach { id ->
            val task = transferQueue.remove(id) ?: return@forEach
            task.keepCheckpoint = task.durable != null || task.pendingUpload != null
            if (id != active?.first) releaseTransfer(task.abandon, task.keepCheckpoint)?.let(released::add)
            updateTransfer(id) {
                val status = it.status.takeIf { status -> task.keepCheckpoint && status in setOf(TransferStatus.Paused, TransferStatus.Failed) }
                    ?: TransferStatus.Interrupted
                it.copy(status = status, canControl = false)
            }
        }
        active?.second?.stop()
        return released
    }

    private fun releaseTransfer(abandon: ((Boolean) -> Unit)?, keep: Boolean = false): Job? =
        abandon?.let { CoroutineScope(Dispatchers.IO).launch { runCatching { it(keep) } } }

    fun calculateHash(uri: Uri, complete: (String) -> Unit) = work(appString(R.string.model_calculating_gcid), {
        withContext(Dispatchers.IO) { transfer.hash(uri) }
    }, complete)

    suspend fun readDriveFolder(parent: String): List<CloudFile> {
        val owner = transferHistory.verifiedAccountScope()
        val stamp = AccountSessions.captureRequestSession(::accountSession)
        val ticket = listingCache.beginRead()
        val response = withContext(AccountSessions.bind(stamp)) { readWithRetry("files", "parent" to parent) } as? JSONArray
            ?: error(appString(R.string.ui_load_failed))
        val files = response.files()
        if (owner != null) withContext(Dispatchers.IO) {
            if (owner == transferHistory.verifiedAccountScope() && isCurrentAccount(stamp)) {
                listingCache.write(owner, parent, files, ticket)
            }
        }
        return files
    }

    fun readCachedDriveFolder(parent: String): List<CloudFile>? =
        transferHistory.verifiedAccountScope()?.let { readSavedDriveDirectory(it,parent) }

    fun watchTransfer(tab: TaskTab, id: String) {
        val owner = transferAccountScope() ?: return
        if (signedIn && id.isNotBlank()) TransferService.watch(getApplication(), tab, id, owner)
    }

    suspend fun cloudTaskSnapshot(id: String, owner: String): JSONObject? {
        if (!signedIn || transferAccountScope() != owner) return null
        val stamp = accountSession()
        val result = withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
            if (api.supportsTaskDetails) api.call("task_detail", "id" to id) as? JSONObject
            else api.call("tasks").objects().firstOrNull { it.optString("id") == id }
        }
        return result.takeIf { signedIn && transferAccountScope() == owner && isCurrentAccount(stamp) }
    }

    suspend fun cloudTaskChildren(id: String, owner: String, pageToken: String?): JSONObject? {
        if (!signedIn || owner != transferAccountScope()) return null
        val stamp = accountSession()
        val page = withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
            if (api.supportsTaskDetails) api.call("task_statuses", "id" to id, "page_token" to pageToken) as? JSONObject else null
        }
        return page.takeIf { signedIn && owner == transferAccountScope() && isCurrentAccount(stamp) }
    }

    suspend fun pollTasks() {
        while (true) {
            delay(5_000)
            if (signedIn && page == Page.Tasks && taskTab == TaskTab.Cloud && busy == null && !loading &&
                records.any { it.optString("phase") in setOf("PHASE_TYPE_PENDING", "PHASE_TYPE_RUNNING") }
            ) {
                val request = refresh() ?: return
                try {
                    request.join()
                } finally {
                    if (!currentCoroutineContext().isActive) request.cancel()
                }
            }
        }
    }

    private suspend fun io(operation: String, vararg args: Pair<String, Any?>): Any? =
        withContext(Dispatchers.IO) { api.call(operation, *args) }

    private suspend fun readWithRetry(operation: String, vararg args: Pair<String, Any?>): Any? =
        try {
            io(operation, *args)
        } catch (error: CloudError) {
            if (error.code != "connect" && error.code != "unavailable" &&
                !(operation == "init" && error.code == "timeout")
            ) throw error
            delay(700)
            io(operation, *args)
        }

    private fun <T> work(label: String, action: suspend () -> T, complete: (T) -> Unit) {
        if (busy != null) return
        busy = label
        val generation = sessionGeneration
        viewModelScope.launch(AccountSessions.bind(accountSession())) {
            try {
                val result = action()
                if (generation == sessionGeneration) complete(result)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (generation != sessionGeneration) return@launch
                notice = error.message ?: appString(R.string.model_action_failed)
                if (error is CloudError && error.code == "auth") {
                    expireSession(error.message)
                } else if (error is CloudError && error.code == "pending") {
                    // The server may already have applied a change whose acknowledgement timed out.
                    invalidateIndexSync()
                    if (signedIn && (canScanFolders || location.search != null)) refresh()
                }
            } finally {
                busy = null
            }
        }
    }
}
