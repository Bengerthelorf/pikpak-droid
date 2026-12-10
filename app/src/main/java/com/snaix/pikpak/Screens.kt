package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Build
import android.os.Parcelable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.SeslProgressBar
import androidx.appcompat.widget.Toolbar
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import dev.oneuiproject.oneui.layout.ToolbarLayout
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import dev.oneuiproject.oneui.navigation.widget.DrawerNavigationView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val primaryDrawerPages = mapOf(
    R.id.nav_files to Page.Files, R.id.nav_media_library to Page.Library,
    R.id.nav_tasks to Page.Tasks,
)
private val drawerPages = primaryDrawerPages + drawerMoreDestinations + (R.id.nav_favorites to Page.Favorites)

internal class WorkspaceView(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
    private val window: LibraryWindow? = null,
) {
    val root: NavDrawerLayout = activity.layoutInflater.inflate(R.layout.workspace, null) as NavDrawerLayout
    val host = FrameLayout(activity).apply {
        addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }
    private val pages: FolderPageLayout = root.findViewById(R.id.workspace_folder_pages)
    private var listing = Listing(root.findViewById(R.id.workspace_list))
    private val list get() = listing.view
    private val rows get() = listing.rows
    private val gridLayout get() = listing.grid
    private val layout get() = list.layoutManager as LinearLayoutManager
    private val refresh: SwipeRefreshLayout = root.findViewById(R.id.workspace_refresh)
    private val workspaceContent: LinearLayout = root.findViewById(R.id.workspace_content)
    private val paneHost: LinearLayout = root.findViewById(R.id.workspace_panes)
    private val folderPane: WideDrivePane = root.findViewById(R.id.workspace_folder_pane)
    private var paneWidth = 0
    private var paneEpoch = 0
    private var libraryLimit = 60
    private var moreLibraryRows = false
    private var latestScreen: ScreenData? = null
    private var paneMoveAllowed: (() -> Boolean)? = null
    private val drawer: DrawerNavigationView = root.findViewById(R.id.workspace_drawer)
    private val drawerGroups = DrawerGroups(activity, root, drawer, model)
    private val drawerAccount = DrawerAccountPanel(activity, root, model)
    private val progress: TextView = root.findViewById<TextView>(R.id.workspace_busy).apply {
        background = activity.themedCardBackground()
    }
    private val pathScroll: HorizontalScrollView = root.findViewById(R.id.workspace_path_scroll)
    private val pathBar: LinearLayout = root.findViewById(R.id.workspace_path)
    private val driveProgress: SeslProgressBar = root.findViewById(R.id.workspace_drive_progress)
    private val libraryScanStatus = LibraryScanStatusView(activity) {
        val owner = model.driveActivityOwner()
        if (owner != null && activity.appPrivacy?.state?.value?.locked != true) {
            LibraryCacheDetailsSheet.show(activity, owner)
        }
    }
    private val libraryScanOverlay: FrameLayout = root.findViewById<FrameLayout>(R.id.workspace_library_cache_overlay).apply {
        addView(libraryScanStatus, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
    }
    private val libraryScrollTail = libraryScanStatus.minimumHeight +
        (libraryScanOverlay.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
    private val scrollPositions = LinkedHashMap<WorkspaceLocation, WorkspaceScroll>(16, 0.75f, true)
    private data class PagePreview(val rows: List<WorkspaceRow>, val spans: Int?, val scrollOffset: Int)
    private val backPreviews = LruCache<WorkspaceLocation, PagePreview>(12)
    private val retainedListings = object : LruCache<WorkspaceLocation, Listing>(4) {
        override fun entryRemoved(evicted: Boolean, key: WorkspaceLocation, oldValue: Listing, newValue: Listing?) {
            if ((evicted || newValue != null && newValue !== oldValue) && oldValue.view.parent == null) {
                oldValue.view.adapter = null
            }
        }
    }
    private var previewListing: Pair<WorkspaceLocation, Listing>? = null
    private var awaitingRestoredRows: WorkspaceLocation? = null
    private var activeLocation: WorkspaceLocation? = null
    private var activeDriveOwner: String? = null
    private var pendingScroll: RowAnchor? = null
    private var requestedAnchor: RowAnchor? = null
    private var lastReveal: FileReveal? = null
    private var activePresentation: DrivePresentation? = null
    private var tasks: WorkspaceTasks? = null
    private var taskMenuState: Pair<TaskTab, Boolean>? = null
    private var searchToolbar: Toolbar? = null
    private var activeSearchView: SearchView? = null
    private var backMotionView: View? = null
    private val observe: Job
    private val routeBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) =
            startBack(backEvent.progress, backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT)
        override fun handleOnBackProgressed(backEvent: BackEventCompat) =
            progressBack(backEvent.progress, backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT)
        override fun handleOnBackCancelled() = cancelBack()
        override fun handleOnBackPressed() = completeBack()
    }
    private val driveSearchBack = if (Build.VERSION.SDK_INT >= 34) DriveSearchBack() else null
    private val backOwnershipObserver = ViewTreeObserver.OnPreDrawListener {
        updateRouteBack()
        true
    }
    private val menuProvider = object : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            val route = activeLocation ?: model.location
            populateToolbar(menu, route.page, route)
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
    }

    @RequiresApi(34)
    private inner class DriveSearchBack : OnBackAnimationCallback {
        private var registered = false

        fun setEnabled(enabled: Boolean) {
            if (registered == enabled) return
            val dispatcher = activity.onBackInvokedDispatcher
            if (enabled) {
                // Drive search has a parent listing to reveal beyond the native search toolbar.
                dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY + 1, this)
            } else dispatcher.unregisterOnBackInvokedCallback(this)
            registered = enabled
        }

        override fun onBackStarted(event: BackEvent) = startBack(event.progress, event.swipeEdge == BackEvent.EDGE_RIGHT)
        override fun onBackProgressed(event: BackEvent) = progressBack(event.progress, event.swipeEdge == BackEvent.EDGE_RIGHT)
        override fun onBackCancelled() = cancelBack()
        override fun onBackInvoked() = completeBack()
    }

    private val libraryShelfPositions = LruCache<String, Parcelable>(24)

    private inner class Listing(val view: WorkspaceList) {
        private val normalBottomPadding = view.paddingBottom
        val rows = WorkspaceAdapter(activity.lifecycleScope, model.previews, model.folderCovers, libraryShelfPositions)
        val linear = LinearLayoutManager(activity)
        val grid = GridLayoutManager(activity, 2).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (rows.isTile(position)) 1 else spanCount
            }
        }
        init {
            view.layoutManager = linear
            view.adapter = rows
            view.itemAnimator = null
            view.isVerticalScrollBarEnabled = false
            view.seslSetFastScrollerEnabled(true)
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (view === list) requestedAnchor = null
            }
            view.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (view !== list || !moreLibraryRows || dy < 0) return
                    val last = (view.layoutManager as? LinearLayoutManager)?.findLastVisibleItemPosition() ?: return
                    if (last < rows.itemCount - 15) return
                    moreLibraryRows = false
                    view.post {
                        if (view === list && activeLocation == model.location) {
                            libraryLimit += 60
                            latestScreen?.let(::render)
                        }
                    }
                }

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (view !== list) return
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) pendingScroll = null
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) saveActiveWorkspaceAnchor()
                }
            })
        }

        fun padForLibrary(location: WorkspaceLocation) {
            val bottom = normalBottomPadding + if (location.page == Page.Library && location.libraryFileId == null) {
                libraryScrollTail
            } else 0
            if (view.paddingBottom != bottom) view.updatePadding(bottom = bottom)
        }
    }

    init {
        if (window != null) root.setDrawerEnabled(false)
        pages.retainOnDetach = { view -> retainedListings.snapshot().values.any { it.view === view } }
        actions.captureWorkspaceAnchor = ::captureWorkspaceAnchor
        paneHost.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            paneWidth = r - l
            val data = latestScreen ?: return@addOnLayoutChangeListener
            if (shouldShowPane(data) != (folderPane.visibility == View.VISIBLE)) {
                val anchor = visibleAnchor()
                render(data)
                if (anchor != null) scrollTo(anchor)
            }
        }
        folderPane.open = { row ->
            val data = latestScreen
            if (data != null && data.location === model.location && !row.current && activity.appPrivacy?.state?.value?.locked != true) {
                val ancestor = data.location.drivePath.firstOrNull { it.folder?.id.orEmpty() == row.id }
                if (ancestor != null) model.openAncestor(ancestor)
                else data.entries.firstOrNull { it.folder && it.id == row.id }?.let(model::openFolder)
            }
        }
        folderPane.accepts = { file, folder ->
            !file.folder && !folder.current && paneMoveAllowed?.invoke() == true &&
                model.entries.any { it.id == file.id && !it.folder }
        }
        folderPane.drop = { file, folder ->
            val allowed = paneMoveAllowed
            if (allowed?.invoke() == true) {
                val move = activity.getString(R.string.ui_move)
                FolderRelocationPicker(activity, model, actions, listOf(file), "move", move, allowed).reviewDrop(folder.id)
            }
        }
        refresh.setOnChildScrollUpCallback { _, _ -> list.canScrollVertically(-1) }
        refresh.setOnRefreshListener {
            if (model.page == Page.Library) return@setOnRefreshListener
            if (model.page == Page.Files || model.page == Page.Favorites) refresh.isRefreshing = false
            actions.refresh()
        }
        activity.addMenuProvider(menuProvider)
        root.lockNavRailOnActionMode = true
        root.lockNavRailOnSearchMode = true
        root.setDrawerLockListener(drawer::updateLock)
        root.setDrawerStateListener { updateRouteBack() }
        root.viewTreeObserver.addOnPreDrawListener(backOwnershipObserver)
        primaryDrawerPages.forEach { (id, page) -> drawer.findMenuItem(id)?.icon = activity.icon(page.icon) }
        drawer.findMenuItem(R.id.nav_offline_library)?.icon = activity.icon(Symbol.OfflineLibrary)
        val settingsLabel = activity.getString(R.string.workspace_settings_title)
        activity.icon(Symbol.Settings)?.let { icon ->
            root.setupHeaderButton(icon, tooltipText = settingsLabel) {
                root.setDrawerOpen(false)
                activity.startActivity(Intent(activity, SettingsActivity::class.java))
            }
            root.findViewById<View>(dev.oneuiproject.oneui.design.R.id.oui_des_drawer_header_button)
                ?.contentDescription = settingsLabel
        }
        drawer.setNavigationItemSelectedListener { menu ->
            if (!menu.isVisible || activity.appPrivacy?.state?.value?.locked == true) return@setNavigationItemSelectedListener false
            if (drawerGroups.toggle(menu.itemId)) return@setNavigationItemSelectedListener false
            if (!model.signedIn || model.driveActivityOwner() != activeDriveOwner) return@setNavigationItemSelectedListener false
            if (menu.itemId == R.id.nav_offline_library) {
                root.setDrawerOpen(false, animate = false)
                actions.offlineLibrary()
                return@setNavigationItemSelectedListener true
            }
            drawerGroups.favorite(menu)?.let { file ->
                // A document opens a dialog or a separate playback window immediately.
                root.setDrawerOpen(false, animate = file.folder)
                actions.openDrawerFavorite(file)
                return@setNavigationItemSelectedListener true
            }
            val page = drawerPages[menu.itemId] ?: return@setNavigationItemSelectedListener false
            model.open(page)
            root.setDrawerOpen(false)
            true
        }
        observe = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.observe { if (model.renewingSession || model.signInRequired) null else currentData() }.collect { data -> data?.let(::render) }
            }
        }
    }

    // Renewal clears the model before the request finishes. Inspect the retained list,
    // including cached library shelves that can render before the full index is ready.
    fun hasContentForRecovery(): Boolean = when (activeLocation?.page) {
        null -> false
        Page.Files, Page.Library -> list.isLaidOut && list.childCount > 0 && rows.hasWorkspaceContent()
        else -> true
    }

    private fun currentData() = ScreenData(
        model.location, model.visibleEntries,
        model.records, model.drawerAccount.takeIf { model.page == Page.Account }, model.selected, model.query,
        model.loading, model.loadError, model.busy, model.showThumbnails, model.listingPresentation, model.coverRevision,
        startupPage = model.startupPage,
        scanTotal = model.entries.count { it.folderStats != null },
        scanPending = model.entries.count { it.folderStats == FolderStats.Pending },
        syncingFolderIndex = model.syncingFolderIndex, hasDriveListing = model.hasDriveListing,
        taskTab = model.taskTab.takeIf { model.page == Page.Tasks },
        searchScope = model.location.search?.scope,
        searchFilters = model.location.search?.filters,
        searchFiltersSupported = model.searchFiltersSupported,
        searchStatus = model.searchStatus,
        savedVideoQueue = model.savedVideoQueue, watchRecords = model.watchRecords, cachedWatchRecords = model.cachedWatchRecords, nextWatchPage = model.nextWatchPage,
        fileReveal = model.fileReveal,
        firstPage = model.firstLibraryPage?.takeIf { it.owner == model.driveActivityOwner() },
        library = model.library?.takeIf { model.page == Page.Library && it.owner == model.driveActivityOwner() },
        libraryScanProgress = model.libraryScanProgress.takeIf { model.page == Page.Library },
        libraryFilter = model.libraryCategory to model.libraryLabel,
        libraryRandomSeed = model.libraryRandomSeed.takeIf { model.page == Page.Library },
        libraryTerm = model.libraryTerm.takeIf { model.page == Page.Library }.orEmpty(),
        libraryBrowseSort = model.libraryBrowseSort to model.libraryBrowseDescending,
        libraryNsfwOrganization = model.libraryNsfwOrganization.takeIf { model.location.libraryBrowse.isNsfwBrowse },
        libraryNsfwExpanded = model.libraryNsfwExpanded,
        libraryNsfwInWatching = model.libraryNsfwInWatching,
        libraryNsfwFilter = model.libraryNsfwFilter,
        driveOwner = model.driveActivityOwner(),
        localTransfers = if (model.page == Page.Tasks) model.localTransfers else emptyList(),
    )

    private fun render(data: ScreenData) {
        if (window != null && !window.containsCurrentRoute()) {
            activity.finish()
            return
        }
        val ownRoute = window?.route ?: generateSequence(data.location) { it.parent }
            .firstOrNull { it.libraryBrowse == null && it.libraryFileId == null } ?: data.location
        if (data.location !== ownRoute) {
            // Keep this window intact while a child is visible, including during a cancelled Back.
            if (activeLocation !== ownRoute) render(data.copy(location = ownRoute))
            openLibraryChildIfNeeded()
            return
        }
        val previousData = latestScreen
        latestScreen = data
        val scan = data.libraryScanProgress
        val previousScan = previousData?.libraryScanProgress
        if (previousData != null && scan != null && previousScan?.phase == scan.phase && scan != previousScan &&
            previousData.copy(libraryScanProgress = scan) == data) {
            renderWorkspaceProgress(data)
            return
        }
        val location = data.location
        val taskTab = data.taskTab
        val libraryHome = location.libraryBrowse == null && data.libraryFilter == (LibraryCategory.All to null) &&
            data.libraryTerm.isBlank() && data.libraryRandomSeed == null &&
            (data.library?.collections?.selected ?: LibraryCollection.All) == LibraryCollection.All
        val expandableToolbar = location.page != Page.Library || libraryHome
        val wantsGrid = location.page == Page.Library && !libraryHome &&
            location.libraryBrowse != LibraryBrowsePage.Watching ||
            location.page == Page.Files && data.presentation.view == DriveView.Icons
        val ownerChanged = activeDriveOwner != data.driveOwner
        if (ownerChanged) {
            activeDriveOwner = data.driveOwner
            scrollPositions.clear()
            backPreviews.evictAll()
            retainedListings.evictAll()
            previewListing = null
            libraryShelfPositions.evictAll()
        }
        val locationChanged = ownerChanged || location != activeLocation
        val presentationChanged = activePresentation != null && activePresentation != model.presentation
        val libraryResultsChanged = !locationChanged && location.page == Page.Library &&
            previousData != null && (previousData.libraryFilter != data.libraryFilter ||
            previousData.libraryTerm != data.libraryTerm || previousData.libraryRandomSeed != data.libraryRandomSeed ||
            previousData.libraryBrowseSort != data.libraryBrowseSort ||
            previousData.libraryNsfwOrganization != data.libraryNsfwOrganization ||
            previousData.libraryNsfwFilter != data.libraryNsfwFilter ||
            previousData.library != null && data.library != null && previousData.library.collections != data.library.collections)
        val keepVisible = if (!locationChanged && !presentationChanged && !libraryResultsChanged &&
            location.page in setOf(Page.Files, Page.Library) &&
            location.search == null && data.query.isBlank() && pendingScroll == null
        ) visibleAnchor() else null
        if (locationChanged) {
            cancelPaneDrag()
            restoreBackMotion(animate = false)
            val previous = activeLocation
            var restoredListing = false
            if (!ownerChanged && previous != null && previous.page != Page.Tasks && pendingScroll == null &&
                rows.itemCount > 0 && (!root.isSearchMode || previous.search != null) && !root.isActionMode
            ) {
                rememberBackPreview(previous)
                visibleAnchor()?.let {
                    scrollPositions[previous] = WorkspaceScroll(it, root.isExpanded, layout === gridLayout, libraryLimit)
                }
                if (scrollPositions.size > 24) scrollPositions.remove(scrollPositions.keys.first())
                retainedListings.put(previous, listing)
            }
            pages.navigate(previous, location, animate = !drawerClosesOnBack(), replaceContent = true) {
                if (taskTab != null) taskPanel().root else {
                    val retained = retainedListings.remove(location)
                    restoredListing = retained != null
                    listing = previewListing?.takeIf { it.first == location }?.second ?: retained ?: newListing()
                    listing.view.apply { id = R.id.workspace_list }
                }
            }
            configureToolbar(location)
            previewListing = null
            if (root.isActionMode) root.endActionMode()
            if (root.isSearchMode) root.endSearchMode()
            val saved = scrollPositions[location]
            pendingScroll = if (restoredListing) null else saved?.let {
                if (it.grid == wantsGrid) it.anchor
                else it.anchor.takeIf { anchor -> anchor.fileId != null }?.copy(offset = 0)
            } ?: model.workspaceAnchor(location)?.let { RowAnchor(it.position, it.offset, it.fileId) }
            awaitingRestoredRows = location.takeIf { restoredListing }
            root.isExpandable = expandableToolbar
            if (expandableToolbar) root.setExpanded(saved?.toolbarExpanded ?: true, false)
            activeLocation = location
            if (location.search != null) beginSearch(location.search.term)
            else if ((previous == null || location.workspaceTabId != null) && data.query.isNotBlank()) beginSearch(data.query)

            // Drive search must close through the route callback on both gestures and button presses.
            routeBack.remove()
            activity.onBackPressedDispatcher.addCallback(activity, routeBack)
        } else if (root.isExpandable != expandableToolbar) {
            root.isExpandable = expandableToolbar
            if (expandableToolbar) root.setExpanded(true, false)
        }
        if (location.search != null && data.query == model.query) {
            activeSearchView?.takeIf { it.query.toString() != data.query }?.setQuery(data.query, false)
        }
        val wantedLayout = if (wantsGrid) gridLayout else listing.linear
        if (wantsGrid) list.configureGrid(location)
        if (layout !== wantedLayout) {
            val side = if (wantsGrid) activity.dp(8) else 0
            list.setPaddingRelative(side, list.paddingTop, side, list.paddingBottom)
            list.layoutManager = wantedLayout
        }
        if (taskTab == null) listing.padForLibrary(location)
        if (locationChanged || presentationChanged || libraryResultsChanged) {
            requestedAnchor = null
            if (!locationChanged) pendingScroll = null
            if (pendingScroll == null && awaitingRestoredRows != location && location.page != Page.Tasks) scrollTo(RowAnchor(0, 0))
        }
        activePresentation = model.presentation
        updateFolderPane(data)
        val section = location.drawerDestination
        drawerGroups.orderPrimaryDestinations(data.startupPage)
        primaryDrawerPages.forEach { (id, destination) ->
            drawer.findMenuItem(id)?.let { item ->
                val checked = destination == section
                if (item.isChecked != checked) item.isChecked = checked
            }
        }
        drawerGroups.select(section)
        refresh.isEnabled = taskTab == null && location.page != Page.Library
        renderWorkspaceProgress(data)
        val inSelection = data.selected.isNotEmpty()
        if (inSelection && !root.isActionMode) beginSelection()
        if (!inSelection && root.isActionMode) root.endActionMode()
        updateRouteBack()
        if (inSelection) root.updateAllSelector(
            count = data.selected.size,
            enabled = data.entries.isNotEmpty(),
            checked = data.entries.isNotEmpty() && data.entries.all { it.id in data.selected },
        )
        val currentTaskMenu = taskTab?.let { it to (data.busy == null) }
        if (currentTaskMenu != taskMenuState) {
            taskMenuState = currentTaskMenu
            activity.invalidateOptionsMenu()
        }
        if (taskTab != null) {
            taskPanel().render(taskTab, data.records, data.localTransfers, data.loading, data.error, data.showThumbnails)
            return
        }
        if (locationChanged) libraryLimit = scrollPositions[location]?.libraryLimit ?: 60
        else if (libraryResultsChanged) libraryLimit = 60
        moreLibraryRows = false
        val items = items(data)
        val keepRestoredRows = awaitingRestoredRows == location && data.loading && data.error == null &&
            if (location.page == Page.Library) data.library == null else data.entries.isEmpty()
        if (!keepRestoredRows) {
            awaitingRestoredRows = null
            rows.submit(items, incremental = location.page == Page.Library || rows.itemCount > 0)
        }
        if (lastReveal !== data.fileReveal) {
            lastReveal = data.fileReveal
            data.fileReveal?.let {
                // The expanded toolbar can cover a revealed row near the bottom of a short list.
                if (root.isExpandable && root.isExpanded) root.setExpanded(false, false)
                pendingScroll = RowAnchor(0, 0, it.id)
            }
        }
        val anchor = pendingScroll ?: keepVisible ?: return
        // The restored route can render once before its directory refresh starts.
        // Keep its saved anchor until a real directory listing (including an empty one) arrives.
        val waitsForDirectory = location.page == Page.Files && location.search == null
        if (pendingScroll != null && !data.hasDriveListing && (waitsForDirectory || data.loading || data.error != null)) return
        val matchingPosition = when {
            anchor.shelfKey != null -> items.indexOfFirst { it.libraryShelf?.key == anchor.shelfKey }
            anchor.fileId == null -> -1
            items.getOrNull(anchor.position)?.let { it.fileId == anchor.fileId && it.groupKey == anchor.groupKey } == true ->
                anchor.position
            anchor.groupKey != null -> items.indexOfFirst { it.fileId == anchor.fileId && it.groupKey == anchor.groupKey }
            else -> items.indexOfFirst { it.fileId == anchor.fileId }
        }
        if (pendingScroll != null) {
            if (matchingPosition < 0 && (anchor.fileId != null || anchor.shelfKey != null) && data.loading) return
            pendingScroll = null
            if (matchingPosition < 0 && data.fileReveal?.id == anchor.fileId && anchor.fileId != null && data.error == null) {
                model.notice = activity.getString(R.string.search_item_no_longer_here)
            }
            if (items.isNotEmpty()) {
                val position = if (matchingPosition >= 0) matchingPosition else anchor.position.coerceAtMost(items.lastIndex)
                val row = items[position]
                scrollTo(anchor.copy(position = position, fileId = row.fileId, groupKey = row.groupKey,
                    shelfKey = row.libraryShelf?.key))
            }
            data.fileReveal?.takeIf { it.id == anchor.fileId }?.let { reveal ->
                list.postDelayed({ model.clearFileReveal(reveal) }, 2_000L)
            }
        } else if (matchingPosition >= 0 && matchingPosition != anchor.position) {
            scrollTo(anchor.copy(position = matchingPosition))
        }
    }

    internal fun openLibraryChildIfNeeded() {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || activity.isFinishing ||
            activity.appPrivacy?.state?.value?.locked == true) return
        val child = generateSequence(model.location) { it.parent }.firstOrNull {
            (it.libraryFileId != null || it.libraryBrowse != null) && it.parent === activeLocation
        } ?: return
        LibraryWindow.open(activity, model, child)
    }

    private fun renderWorkspaceProgress(data: ScreenData) {
        val page = data.location.page
        val drivePage = page == Page.Files || page == Page.Favorites
        // Reserve the gap for the drive page so the list stays put when the progress changes.
        val topSpacing = if (drivePage) activity.dp(6) else 0
        if (workspaceContent.paddingTop != topSpacing) workspaceContent.updatePadding(top = topSpacing)
        val scan = data.libraryScanProgress
        libraryScanOverlay.showWhen(scan != null)
        libraryScanStatus.bind(scan)
        val busy = data.busy
        progress.showWhen(scan == null && busy != null && data.localTransfers.none { it.status == TransferStatus.Running })
        if (progress.text != busy.orEmpty()) progress.text = busy.orEmpty()
        refresh.isRefreshing = refresh.isEnabled && scan == null && !drivePage && data.loading
        if (scan != null) {
            driveProgress.bindLibraryScan(scan)
            driveProgress.contentDescription = activity.getString(scan.phase.title)
            driveProgress.showWhen(true)
            return
        }
        if (!drivePage || data.error != null || !(data.loading || data.scanPending > 0 || data.syncingFolderIndex)) {
            driveProgress.showWhen(false)
            return
        }
        val completed = data.scanTotal - data.scanPending
        driveProgress.isIndeterminate = data.loading || data.syncingFolderIndex || completed == 0
        if (!driveProgress.isIndeterminate) {
            driveProgress.max = data.scanTotal
            driveProgress.progress = completed
        }
        driveProgress.contentDescription = when {
            data.searchStatus?.updating == true -> activity.getString(R.string.search_index_updating)
            data.loading -> appString(R.string.ui_loading_file_list)
            data.syncingFolderIndex -> appString(R.string.ui_syncing_folder_stats)
            else -> appString(R.string.ui_folder_scan_progress, completed, data.scanTotal)
        }
        driveProgress.showWhen(true)
    }

    private fun taskPanel(): WorkspaceTasks = tasks ?: WorkspaceTasks(
        activity.layoutInflater.inflate(R.layout.workspace_tasks, pages, false),
        activity.lifecycleScope, model, actions,
    ).also { tasks = it }

    internal fun saveActiveWorkspaceAnchor() {
        val target = activeLocation ?: return
        if (target.workspaceTabId == null) return
        captureWorkspaceAnchor()?.let { model.saveWorkspaceAnchor(target, it) }
    }

    private fun captureWorkspaceAnchor(): DriveWorkspaceAnchor? {
        if (activeLocation !== model.location || pendingScroll != null || root.isActionMode) return null
        return visibleAnchor(onlyFiles = true)?.let { DriveWorkspaceAnchor(it.position, it.offset, it.fileId) }
    }

    private fun visibleAnchor(onlyFiles: Boolean = false): RowAnchor? {
        // A cache render and a network render can both arrive before RecyclerView lays out its children.
        requestedAnchor?.takeIf { !onlyFiles || it.fileId != null }?.let { return it }
        val first = layout.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return null
        val library = activeLocation?.page == Page.Library
        var fallback: RowAnchor? = null
        for (position in first..layout.findLastVisibleItemPosition()) {
            val view = layout.findViewByPosition(position) ?: continue
            val anchor = RowAnchor(position, layout.getDecoratedTop(view) - list.paddingTop,
                view.getTag(R.id.workspace_list) as? String, rows.groupKey(position), rows.shelfKey(position))
            if ((!onlyFiles && (!library && first == 0 || anchor.shelfKey != null)) || anchor.fileId != null) return anchor
            if (!onlyFiles && fallback == null) fallback = anchor
        }
        return fallback
    }

    private fun scrollTo(anchor: RowAnchor) {
        requestedAnchor = anchor
        layout.scrollToPositionWithOffset(anchor.position, anchor.offset)
    }

    private fun rememberBackPreview(location: WorkspaceLocation) {
        val first = layout.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val spans = gridLayout.spanCount.takeIf { layout === gridLayout }
        val start = if (spans == null) first else first - gridLayout.spanSizeLookup.getSpanIndex(first, spans)
        val top = layout.findViewByPosition(first)?.let { layout.getDecoratedTop(it) - list.paddingTop } ?: 0
        backPreviews.put(location, PagePreview(rows.previewRows(start), spans, top))
    }

    private fun createBackPreview(target: WorkspaceLocation): RecyclerView {
        val retained = retainedListings.get(target)?.takeIf { it.view.parent == null }
        if (retained != null) {
            previewListing = target to retained
            return retained.view
        }
        val preview = newListing()
        previewListing = target to preview
        val view = preview.view
        val saved = backPreviews.get(target)
        saved?.spans?.let {
            view.configureGrid(target)
            preview.grid.spanCount = it
            view.layoutManager = preview.grid
            val side = activity.dp(8)
            view.setPaddingRelative(side, view.paddingTop, side, view.paddingBottom)
        }
        preview.padForLibrary(target)
        preview.rows.submit(saved?.rows ?: listOf(WorkspaceRow(target.title, section = true)))
        (view.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, saved?.scrollOffset ?: 0)
        view.seslSetFastScrollerEnabled(false)
        return view
    }

    private fun newListing() = Listing(activity.layoutInflater.inflate(R.layout.workspace_list, pages, false) as WorkspaceList)

    private fun configureToolbar(location: WorkspaceLocation) {
        root.setTitle(location.title)
        val path = location.drivePath
        val hasTabs = location.workspaceTabId != null && location.search == null
        pathScroll.showWhen(path.size > 1 || hasTabs)
        pathBar.removeAllViews()
        if (path.size > 1) {
            path.forEachIndexed { index, node ->
                if (index > 0) pathBar.addView(activity.label("›", 15f, secondary = true).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                pathBar.addView(activity.label(node.title, 14f, secondary = node === location).apply {
                    gravity = Gravity.CENTER
                    minimumHeight = activity.dp(48)
                    maxWidth = (activity.resources.displayMetrics.widthPixels * 0.75f).toInt()
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    setPaddingRelative(activity.dp(10), 0, activity.dp(10), 0)
                    if (node !== location) {
                        isFocusable = true
                        selectableBackground()
                        setOnClickListener { model.openAncestor(node) }
                    }
                })
            }
        }
        if (hasTabs) {
            pathBar.addView(activity.label(appString(R.string.workspace_tabs), 14f).apply {
                gravity = Gravity.CENTER
                minimumHeight = activity.dp(48)
                setPaddingRelative(activity.dp(16), 0, activity.dp(16), 0)
                isFocusable = true
                selectableBackground()
                setOnClickListener { actions.workspaceTabs() }
            })
        }
        if (path.size > 1 || hasTabs) {
            pathScroll.post { pathScroll.scrollTo(if (pathScroll.layoutDirection == View.LAYOUT_DIRECTION_RTL) 0 else pathBar.width, 0) }
        }
        root.setSubtitle(location.folder?.takeIf { path.isEmpty() }?.let {
            generateSequence(location.parent) { it.parent }
                .takeWhile { it.page == location.page && it.search == null }.toList().asReversed()
                .joinToString(" / ") { it.title }.ifEmpty { location.parent?.title.orEmpty() }
        })
        root.showNavigationButtonAsBack = location.showsUp
        root.showNavigationButton = true
        root.setNavigationButtonTooltip(activity.getString(if (location.showsUp) R.string.drawer_back else R.string.drawer_open))
        // The compact One UI drawer ignores setNavigationButtonOnClickListener on NavDrawerLayout.
        // Route its actual toolbar Up button directly to this workspace's parent.
        root.toolbar.setNavigationOnClickListener {
            when {
                window != null -> activity.onBackPressedDispatcher.onBackPressed()
                location.showsUp -> location.parent?.let(model::openAncestor)
                else -> root.setDrawerOpen(root.drawerOffset == 0f)
            }
        }
        activity.invalidateOptionsMenu()
    }

    private fun populateToolbar(menu: Menu, page: Page, route: WorkspaceLocation = model.location) {
        val filePage = page in setOf(Page.Files, Page.Favorites, Page.Trash, Page.SharedFiles)
        val fullWidthDrive = page == Page.Files && activity.resources.configuration.screenWidthDp >= 360
        val fileActionPlacement = if (fullWidthDrive) MenuItem.SHOW_AS_ACTION_ALWAYS else MenuItem.SHOW_AS_ACTION_IF_ROOM
        if (filePage) menu.entry(appString(R.string.ui_search), Symbol.Search, showAsAction = fileActionPlacement) {
            if (page == Page.Files && model.location.search == null) model.searchDrive() else beginSearch(model.query)
        }
        when (page) {
            Page.Files -> menu.entry(appString(R.string.ui_add), Symbol.Plus, showAsAction = MenuItem.SHOW_AS_ACTION_ALWAYS, action = actions::create)
            Page.Tasks -> when (model.taskTab) {
                TaskTab.Cloud -> menu.entry(appString(R.string.ui_new_cloud_download), Symbol.Plus, icon = true, enabled = model.busy == null) { actions.addTask() }
                TaskTab.Upload -> menu.entry(appString(R.string.ui_upload_to_cloud), Symbol.Plus, icon = true, enabled = model.busy == null, action = actions::newUpload)
                TaskTab.Download -> Unit
            }
            Page.Library -> {
                val browse = route.libraryBrowse
                if (browse.isNsfwBrowse) {
                    menu.entry(appString(R.string.ui_view_options), Symbol.ViewOptions, icon = true, action = actions.library::sortBrowse)
                } else if (browse is LibraryBrowsePage.Genre || browse is LibraryBrowsePage.Category) {
                    menu.entry(appString(R.string.ui_sort_by), Symbol.Sort, icon = true, action = actions.library::sortBrowse)
                }
                if (browse.isNsfwBrowse) {
                    menu.entry(appString(R.string.library_nsfw_actors), Symbol.Person, action = actions.library::filterNsfwActors)
                    menu.entry(appString(R.string.library_nsfw_tags), Symbol.Tag, action = actions.library::filterNsfwTags)
                }
                if (browse != null) return
                menu.entry(appString(R.string.ui_search), Symbol.Search, icon = true, action = actions.library::searchWall)
                menu.entry(appString(R.string.library_sources), Symbol.Folder, icon = true, action = actions.library::folders)
                menu.entry(appString(R.string.library_filter), Symbol.ViewOptions, action = actions.library::filters)
                menu.entry(appString(R.string.library_random), Symbol.Video, action = actions.library::randomOptions)
            }
            Page.Shares -> menu.entry(appString(R.string.ui_open_share), Symbol.Plus, icon = true) { actions.openShare() }
            Page.SharedFiles -> {
                if (model.currentFollowShare() != null) {
                    menu.entry(appString(R.string.follow_share_action), Symbol.Star, icon = true, action = actions::followShare)
                }
                menu.entry(appString(R.string.ui_save_all_shared), Symbol.Download, icon = true) { actions.saveShare(model.entries) }
            }
            else -> Unit
        }
        if (filePage) menu.entry(appString(R.string.ui_view_options), Symbol.ViewOptions, showAsAction = fileActionPlacement, action = actions::viewOptions)
        if (page in setOf(Page.Files, Page.Favorites, Page.Trash)) {
            menu.entry(appString(R.string.batch_history), Symbol.Clock, action = actions.batch::history)
        }
        if (page == Page.Files) menu.entry(appString(R.string.workspace_tabs), Symbol.Folder, action = actions::workspaceTabs)
        if (page == Page.Files && model.location.search == null) {
            menu.entry(appString(R.string.drive_file_tree_menu), Symbol.GroupBy, action = actions::showDriveFileTree)
        }
        if (page == Page.Files) menu.entry(appString(R.string.space_title), Symbol.FileSize, action = actions.driveSpace::open)
        if (page == Page.Files) menu.entry(appString(R.string.duplicate_title), Symbol.Copy, action = actions.duplicates::open)
        if (page != Page.Tasks || model.taskTab == TaskTab.Cloud) {
            menu.entry(appString(R.string.ui_refresh), Symbol.Refresh, enabled = page != Page.Tasks || model.busy == null, action = actions::refresh)
        }
        if (page == Page.Trash) menu.entry(appString(R.string.ui_empty_trash), Symbol.Trash, action = actions::emptyTrash)
    }

    private fun beginSearch(initialQuery: String = "") {
        val origin = model.location
        if (origin.search == null && initialQuery.isEmpty()) {
            visibleAnchor()?.let {
                scrollPositions[origin] = WorkspaceScroll(it, root.isExpanded, layout === gridLayout, libraryLimit)
            }
        }
        var acceptingEdits = false
        root.startSearchMode(object : ToolbarLayout.SearchModeListener {
            override fun onSearchModeToggle(searchView: SearchView, isActive: Boolean) {
                searchView.queryHint = activity.getString(if (origin.search != null) R.string.search_input_hint else R.string.search_list_hint)
                if (isActive) {
                    searchToolbar = searchView.parent as? Toolbar
                    if (searchView.query.toString() != initialQuery) searchView.setQuery(initialQuery, false)
                    activeSearchView = searchView
                    acceptingEdits = true
                } else {
                    acceptingEdits = false
                    // One UI fades search back in when selection ends. Cancel that animation
                    // when search closes before its end action can show the toolbar again.
                    (searchView.parent as? Toolbar)?.let { searchToolbar ->
                        searchToolbar.animate().cancel()
                        searchToolbar.visibility = View.GONE
                    }
                    if (backMotionView === searchToolbar) restoreBackMotion(animate = false)
                    searchToolbar = null
                    if (activeSearchView === searchView) activeSearchView = null
                    if (model.location == origin) {
                        if (origin.search != null) model.back() else if (model.query.isNotEmpty()) {
                            pendingScroll = scrollPositions[origin]?.anchor
                            model.editQuery("")
                        }
                    }
                }
                updateRouteBack()
            }

            override fun onQueryTextChange(newText: String): Boolean {
                if (acceptingEdits && model.location == origin) model.editQuery(newText)
                return true
            }

            override fun onQueryTextSubmit(query: String): Boolean {
                WindowCompat.getInsetsController(activity.window, root).hide(WindowInsetsCompat.Type.ime())
                if (model.location == origin && origin.search != null && query.isNotBlank()) model.refresh()
                return true
            }
        }, ToolbarLayout.SearchModeOnBackBehavior.DISMISS, predictiveBackEnabled = origin.search == null)
    }

    private fun beginSelection() {
        root.startActionMode(object : ToolbarLayout.ActionModeListener {
            override fun onInflateActionMenu(menu: Menu, menuInflater: MenuInflater) {
                val item = if (model.page == Page.SharedFiles) {
                    menu.add(Menu.NONE, R.id.selection_save_share, Menu.NONE, appString(R.string.ui_save_selected)).setIcon(activity.icon(Symbol.Download))
                } else {
                    menu.add(Menu.NONE, R.id.selection_file_actions, Menu.NONE, appString(R.string.ui_actions)).setIcon(activity.icon(Symbol.More))
                }
                item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            override fun onEndActionMode() {
                model.clearSelection()
                updateRouteBack()
            }
            // One UI copies these items between its action bars and forwards clicks by ID.
            override fun onMenuItemClicked(item: MenuItem): Boolean {
                when (item.itemId) {
                    R.id.selection_file_actions -> actions.selectionMenu()
                    R.id.selection_save_share -> actions.saveShare(model.chosen)
                    else -> return false
                }
                return true
            }
            override fun onSelectAll(isChecked: Boolean) { model.selectVisible() }
        }, searchOnActionMode = ToolbarLayout.SearchOnActionMode.NoDismiss)
    }

    private fun Menu.entry(
        title: String,
        glyph: Symbol,
        icon: Boolean = false,
        enabled: Boolean = true,
        showAsAction: Int = if (icon) MenuItem.SHOW_AS_ACTION_IF_ROOM else MenuItem.SHOW_AS_ACTION_NEVER,
        action: () -> Unit,
    ) {
        val drawable = activity.icon(glyph)
        add(title).apply {
            this.icon = drawable
            isEnabled = enabled
            setShowAsAction(if (drawable != null) showAsAction else MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener { action(); true }
        }
    }

    private fun backDestination() = model.location.returnTo ?: model.location.parent

    private fun drawerClosesOnBack() = root.drawerOffset > 0f && !root.isDrawerLocked() &&
        (!root.isLargeScreenMode || root.closeNavRailOnBack && !root.isSearchMode && !root.isActionMode)

    private fun usesNativeBack() = drawerClosesOnBack() || root.isActionMode ||
        root.isSearchMode && model.location.search == null

    private fun hasInPlaceBackMode() = model.selected.isNotEmpty() ||
        model.location.search == null && model.query.isNotBlank()

    private fun startBack(progress: Float, fromRight: Boolean) {
        if (usesNativeBack()) return
        if (hasInPlaceBackMode()) {
            backMotionView = list
        } else {
            val target = backDestination() ?: return
            val direction = if (fromRight) -1f else 1f
            backMotionView = searchToolbar
            pages.startBack(target, direction) { createBackPreview(target) }
        }
        progressBack(progress, fromRight)
    }

    private fun progressBack(progress: Float, fromRight: Boolean) {
        pages.progressBack(progress)
        backMotionView?.previewBackGesture(progress, fromRight)
    }

    private fun cancelBack() {
        pages.cancelBack()
        previewListing = null
        restoreBackMotion(animate = true)
    }

    private fun restoreBackMotion(animate: Boolean) {
        backMotionView?.restoreBackGesture(animate)
        backMotionView = null
    }

    private fun completeBack() {
        restoreBackMotion(animate = hasInPlaceBackMode())
        if (backDestination() == null || usesNativeBack() || hasInPlaceBackMode()) pages.cancelBack()
        if (handleBack()) return
        if (Build.VERSION.SDK_INT >= 34) driveSearchBack?.setEnabled(false)
        routeBack.isEnabled = false
        activity.onBackPressedDispatcher.onBackPressed()
    }

    private fun updateRouteBack() {
        if (window != null) return // Android owns cross-activity Back, including cancellation.
        val nativeBack = usesNativeBack()
        val previewDriveSearch = !nativeBack && root.isSearchMode && model.location.search != null
        val imeVisible = (nativeBack || previewDriveSearch) &&
            ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        // The native toolbar unregisters while the IME is visible. Retain commit-only fallback
        // for Back dispatched directly to the Activity during this interval.
        val enabled = (!nativeBack || imeVisible) &&
            (nativeBack || backDestination() != null || root.isSearchMode || hasInPlaceBackMode())
        if (routeBack.isEnabled != enabled) routeBack.isEnabled = enabled
        if (Build.VERSION.SDK_INT >= 34) {
            driveSearchBack?.setEnabled(previewDriveSearch && !imeVisible)
        }
    }

    private fun handleBack(): Boolean = when {
        drawerClosesOnBack() -> { root.setDrawerOpen(false); true }
        root.isActionMode -> { root.endActionMode(); true }
        root.isSearchMode -> { root.endSearchMode(); true }
        else -> model.back()
    }

    fun dispose() {
        cancelPaneDrag()
        latestScreen = null
        actions.captureWorkspaceAnchor = { null }
        restoreBackMotion(animate = false)
        if (Build.VERSION.SDK_INT >= 34) driveSearchBack?.setEnabled(false)
        root.viewTreeObserver.removeOnPreDrawListener(backOwnershipObserver)
        routeBack.remove()
        root.setDrawerStateListener(null)
        backPreviews.evictAll()
        retainedListings.evictAll()
        previewListing = null
        observe.cancel()
        drawerGroups.dispose()
        drawerAccount.dispose()
        tasks?.dispose()
        pages.settle()
        list.adapter = null
        activity.removeMenuProvider(menuProvider)
    }

    private fun shouldShowPane(data: ScreenData) =
        paneWidth >= activity.dp(840) && data.location.drivePath.isNotEmpty() && data.query.isBlank()

    private fun updateFolderPane(data: ScreenData) {
        val shown = shouldShowPane(data)
        if (!shown && folderPane.visibility == View.VISIBLE) {
            val hadFocus = folderPane.hasFocus()
            cancelPaneDrag()
            if (hadFocus) list.requestFocus()
        }
        folderPane.showWhen(shown)
        if (!shown) return
        val path = data.location.drivePath
        val folders = path.mapIndexed { depth, node ->
            PaneFolder(node.folder?.id.orEmpty(), node.title, depth, node === data.location)
        }
        val children = data.entries.asSequence().filter(CloudFile::folder)
            .filterNot { file -> folders.any { it.id == file.id } }.distinctBy(CloudFile::id)
            .map { PaneFolder(it.id, it.name, path.size, false) }
        folderPane.submit(folders + children.toList())
    }

    internal fun cancelPaneDrag() {
        paneEpoch++
        paneMoveAllowed = null
        folderPane.cancelDrag()
    }

    private fun startPaneDrag(file: CloudFile, source: View): Boolean {
        val stamp = model.accountSession() ?: return false
        val origin = model.location
        val epoch = ++paneEpoch
        fun allowed() = folderPane.isShown && paneEpoch == epoch && model.location === origin && model.signedIn &&
            model.isCurrentAccount(stamp) && model.busy == null && model.selected.isEmpty() &&
            activity.appPrivacy?.state?.value?.locked != true
        if (!allowed()) return false
        paneMoveAllowed = ::allowed
        return folderPane.beginDrag(file, source)
    }

    private fun items(data: ScreenData): List<WorkspaceRow> = buildList {
        val page = data.location.page
        val errorRow = data.error?.let {
            WorkspaceRow(if (data.hasDriveListing) appString(R.string.ui_refresh_error_retry) else appString(R.string.ui_load_failed), it, Symbol.Info, action = actions::refresh)
        }
        if (errorRow != null) add(errorRow)
        when (page) {
            Page.Files, Page.Favorites, Page.Trash, Page.SharedFiles -> {
                val search = data.location.search
                val filters = data.searchFilters
                if (search != null && filters != null && data.selected.isEmpty()) {
                    val detail = actions.driveSearch.describe(data.searchScope ?: DriveSearchScope.EntireDrive,
                        search.origin, filters, data.searchFiltersSupported)
                    add(WorkspaceRow(activity.getString(R.string.search_filters), detail, Symbol.ViewOptions,
                        action = actions.driveSearch::filters))
                    add(WorkspaceRow(activity.getString(R.string.search_saved), icon = Symbol.Star,
                        action = actions.driveSearch::saved))
                }
                val filteredSearch = filters?.isActive == true
                if (data.location.search != null && data.query.isBlank() && !filteredSearch) {
                    add(WorkspaceRow(activity.getString(R.string.search_drive_empty_query), icon = Symbol.Search))
                    return@buildList
                }
                val status = data.searchStatus
                if (status != null && data.location.search?.indexed == true && data.selected.isEmpty()) {
                    val title = when {
                        filteredSearch && data.searchFiltersSupported == false -> R.string.search_filters_unavailable
                        status.failure != null -> R.string.search_update_failed
                        status.updating -> R.string.search_index_updating
                        status.cached -> R.string.search_index_cached
                        status.sessionOnly -> R.string.search_index_session_only
                        !status.complete -> R.string.search_index_partial
                        else -> null
                    }
                    title?.let {
                        val detail = listOfNotNull(
                            if (status.cached && (status.updating || status.failure != null)) activity.getString(R.string.search_index_cached)
                                else if (status.sessionOnly && (status.updating || status.failure != null)) activity.getString(R.string.search_index_session_only)
                                else if (!status.complete && it != R.string.search_index_partial) activity.getString(R.string.search_index_partial) else null,
                            status.failure?.takeUnless { message -> message == activity.getString(it) },
                        ).joinToString(" · ").ifEmpty { null }
                        add(WorkspaceRow(activity.getString(it), detail, Symbol.Info,
                            action = if (status.failure != null && it != R.string.search_filters_unavailable) actions::refresh else null))
                    }
                }
                if (data.location.search != null && data.entries.isNotEmpty() && data.selected.isEmpty()) {
                    val count = status?.count ?: data.entries.size
                    add(WorkspaceRow(activity.getString(R.string.search_results_heading),
                        if (count > data.entries.size) activity.getString(R.string.search_shown_match_count, data.entries.size, count)
                        else activity.getString(R.string.search_drive_match_count, count), section = true))
                }
                if (status != null && !data.loading && data.selected.isEmpty()) {
                    if (status.page > 0) add(WorkspaceRow(activity.getString(R.string.search_previous_page), icon = Symbol.Back) {
                        model.changeSearchPage(forward = false)
                        list.scrollToPosition(0)
                    })
                    if (status.hasNextPage) add(WorkspaceRow(activity.getString(R.string.search_next_page), icon = Symbol.ChevronEnd) {
                        model.changeSearchPage(forward = true)
                        list.scrollToPosition(0)
                    })
                }
                if (data.query.isBlank() && data.selected.isEmpty()) {
                    if (data.entries.isNotEmpty() && (page != Page.Files || data.presentation.grouping == DriveGrouping.None)) add(WorkspaceRow(
                        if (page == Page.SharedFiles) appString(R.string.ui_files_in_share) else if (page == Page.Trash) appString(R.string.ui_deleted_items) else appString(R.string.ui_files),
                        appString(R.string.ui_items_count, data.entries.size), section = true,
                    ))
                }
                val useTiles = page == Page.Files && data.presentation.view == DriveView.Icons
                val presentation = data.presentation
                val sections = if (page == Page.Files) data.presentation.sections(data.entries)
                    else listOf(DriveSection(null, data.entries))
                for (section in sections) {
                    section.label?.let { add(WorkspaceRow(it, appString(R.string.ui_items_count, section.entries.size), section = true)) }
                    for (file in section.entries) {
                        val thumbnail = if (data.showThumbnails && !file.folder && file.thumbnail != null) {
                            PreviewFile(file, canRefreshLink = page == Page.Files || page == Page.Favorites)
                        } else null
                        val previewThumbnail = if (thumbnail != null && data.selected.isEmpty() && page != Page.Trash) {
                            { actions.quickPreview(file) }
                        } else null
                        add(WorkspaceRow(
                            file.name, icon = file.typeSymbol,
                            fileId = file.id,
                            revealed = data.fileReveal?.id == file.id,
                            selected = if (data.selected.isEmpty()) null else file.id in data.selected,
                            onLongClick = {
                                if (page == Page.Files && file.folder && model.selected.isEmpty()) actions.fileMenu(file)
                                else model.select(file)
                            },
                            overflow = if (data.selected.isEmpty()) ({ actions.fileMenu(file) }) else null,
                            drag = if (folderPane.visibility == View.VISIBLE && !file.folder && data.selected.isEmpty() &&
                                data.busy == null) ({ source -> startPaneDrag(file, source) }) else null,
                            deferredDetail = { presentation.rowDetail(file) },
                            thumbnail = thumbnail,
                            previewThumbnail = previewThumbnail,
                            tile = if (useTiles) DriveTile(file.folder,
                                if (file.folder && data.showThumbnails) model.folderCover(file) else null,
                                data.coverRevision,
                            ) else null,
                        ) { actions.openFile(file) })
                    }
                }
                if (data.entries.isEmpty() && (!filteredSearch || status?.complete == true) &&
                    (data.hasDriveListing || (data.error == null && !data.loading))) {
                    val (title, icon) = when {
                        data.searchScope == DriveSearchScope.EntireDrive && status?.complete == false ->
                            R.string.search_partial_empty to Symbol.Search
                        filteredSearch || data.query.isNotBlank() -> R.string.ui_no_matching_files to Symbol.Search
                        page == Page.Trash -> R.string.ui_trash_empty to Symbol.Trash
                        page == Page.Favorites -> R.string.ui_no_favorites to Symbol.Star
                        else -> R.string.ui_no_files to Symbol.Empty
                    }
                    add(WorkspaceRow(appString(title), icon = icon))
                    if (page == Page.Files && data.query.isBlank() && !filteredSearch) {
                        add(WorkspaceRow(appString(R.string.ui_add), icon = Symbol.Plus, action = actions::create))
                    }
                }
            }
            Page.Tasks -> Unit
            Page.Library -> if (data.library == null && data.firstPage != null && data.error == null &&
                data.location.libraryBrowse == null && data.libraryTerm.isEmpty()) {
                addAll(data.firstPage.rows(model))
            } else addAll(actions.library.rows(data.library, data.libraryFilter, data.loading, data.error,
                data.showThumbnails, data.libraryRandomSeed, data.libraryTerm, data.location.libraryBrowse, data.libraryBrowseSort,
                data.libraryNsfwExpanded, data.libraryNsfwInWatching, data.libraryNsfwFilter, data.libraryNsfwOrganization,
                scanningFiles = data.libraryScanProgress?.phase == LibraryScanPhase.Files,
                limit = libraryLimit, more = { moreLibraryRows = true }))
            Page.Shares -> {
                if (data.records.isEmpty() && !data.loading && data.error == null) {
                    add(WorkspaceRow(appString(R.string.ui_no_shares), appString(R.string.ui_create_share_hint), Symbol.Share))
                }
                data.records.map(ListedShare::from).forEach { share ->
                    add(WorkspaceRow(share.title, share.rowSummary, if (share.protected) Symbol.Lock else Symbol.Share) {
                        actions.shareMenu(share)
                    })
                }
                add(WorkspaceRow(appString(R.string.ui_open_share), appString(R.string.ui_open_share_hint), Symbol.Link) { actions.openShare() })
                if (model.supportsShareBrowsing) {
                    add(WorkspaceRow(appString(R.string.follow_share_list), icon = Symbol.Star) { actions.followedShares() })
                }
            }
            Page.Account -> {
                val account = data.account
                if (account != null) {
                    add(WorkspaceRow(account.displayName ?: appString(R.string.ui_pikpak_account), icon = Symbol.Person))
                }
                account?.membership?.let { membership ->
                    val status = membership.status?.let {
                        when (it.lowercase()) {
                            "ok", "active" -> appString(R.string.ui_membership_active)
                            "expired" -> appString(R.string.ui_membership_expired)
                            else -> it
                        }
                    }
                    val expiry = membership.expiry?.take(10)?.let { appString(R.string.ui_expires_on, it) }
                    val detail = listOfNotNull(membership.tier, status, expiry).joinToString(" · ")
                    if (detail.isNotEmpty()) add(WorkspaceRow(appString(R.string.ui_membership), detail, Symbol.Star))
                }
                account?.storage?.let {
                    add(WorkspaceRow(appString(R.string.ui_cloud_capacity), it.detail(), Symbol.Folder))
                }
                account?.trashUsage?.let {
                    add(WorkspaceRow(appString(R.string.ui_trash_size), readableBytes(it), Symbol.Trash))
                }
                val bandwidthExpiry = account?.bandwidthExpiry?.take(10)?.let { appString(R.string.ui_expires_on, it) }
                if (!account?.bandwidth.isNullOrEmpty() || bandwidthExpiry != null) {
                    add(WorkspaceRow(appString(R.string.ui_transfer_quota), bandwidthExpiry, section = true))
                    account?.bandwidth?.forEach { (kind, quota) ->
                        val remaining = quota.remaining
                        val detail = if (remaining != null && quota.limit != null) {
                            appString(R.string.ui_quota_remaining_of_total, readableBytes(remaining), readableBytes(quota.limit))
                        } else quota.detail()
                        add(WorkspaceRow(kind.label, detail))
                    }
                }
                add(WorkspaceRow(appString(R.string.ui_cloud_tools), section = true))
                add(WorkspaceRow(appString(R.string.ui_play_local_video), icon = Symbol.Play, action = actions.chooseLocalVideo))
                add(WorkspaceRow(appString(R.string.ui_calculate_local_gcid), icon = Symbol.Hash, action = actions.chooseHash))
                if (model.canSwitchAccounts && activity is MainActivity) {
                    add(WorkspaceRow(appString(R.string.account_switch), icon = Symbol.Person) { activity.chooseAccount(model) })
                }
                add(WorkspaceRow(appString(R.string.ui_sign_out), icon = Symbol.Exit) {
                    actions.confirm(appString(R.string.ui_sign_out), appString(R.string.ui_sign_out_confirm), appString(R.string.ui_confirm_sign_out)) { model.logout() }
                })
            }
            Page.WatchHistory -> {
                val queue = data.savedVideoQueue
                val upcoming = queue?.takeIf { it.ended }?.around(1)?.firstOrNull()
                val continuing = data.watchRecords.asSequence()
                    .filter { !it.finished && (it.positionMs ?: 0) > 0 && it.fileId != queue?.current && it.fileId != upcoming?.id }
                    .distinctBy(WatchRecord::fileId).take(5).toList()
                fun cover(file: CloudFile): PreviewFile? = if (data.showThumbnails) {
                    PreviewFile(file, canRefreshLink = true, fetchMissing = true)
                } else null
                if (queue != null || continuing.isNotEmpty()) {
                    add(WorkspaceRow(appString(R.string.queue_continue), section = true))
                    if (queue != null) {
                        val video = upcoming ?: queue.currentVideo
                        val detail = when {
                            upcoming != null -> appString(R.string.queue_next)
                            queue.ended -> appString(R.string.watch_finished)
                            else -> watchProgress(queue.position, queue.duration)
                        }
                        add(WorkspaceRow(video.title, detail, Symbol.Play, thumbnail = cover(video.file())) {
                            actions.resumeVideoQueue(queue)
                        })
                    }
                    continuing.forEach { record ->
                        val file = CloudFile(record.fileId, record.title, folder = false)
                        add(WorkspaceRow(record.title, watchProgress(record.positionMs, record.durationMs),
                            Symbol.Play, thumbnail = cover(file)) { actions.playHistory(record) })
                    }
                }
                val heading = if (data.cachedWatchRecords) R.string.watch_cached else R.string.watch_cloud
                add(WorkspaceRow(appString(heading), section = true))
                val dateFormat = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                for (record in data.watchRecords) {
                    val progress = if (record.finished) appString(R.string.watch_finished)
                        else watchProgress(record.positionMs, record.durationMs)
                    val date = record.updatedAt?.cloudInstant()?.let { dateFormat.format(java.util.Date.from(it)) }
                    val detail = if (date != null) appString(R.string.watch_detail, progress, date) else progress
                    add(WorkspaceRow(record.title, detail, Symbol.Play, fileId = record.fileId) { actions.playHistory(record) })
                }
                if (!data.loading && data.nextWatchPage != null) {
                    add(WorkspaceRow(appString(R.string.watch_more), icon = Symbol.Clock, action = model::loadMoreWatchHistory))
                }
                if (queue == null && data.watchRecords.isEmpty() && !data.loading && data.error == null) {
                    add(WorkspaceRow(appString(R.string.watch_empty), icon = Symbol.Play))
                }
            }
            Page.Recent -> {
                data.records.forEach { event ->
                    val type = event.stringOrNull("type_name") ?: event.stringOrNull("type")
                    val name = event.stringOrNull("file_name") ?: event.optJSONObject("reference_resource")?.stringOrNull("name")
                    val time = event.stringOrNull("created_time")?.displayTime()
                    add(WorkspaceRow(name ?: type ?: appString(R.string.ui_file_activity), listOfNotNull(type, time).distinct().joinToString(" · "), Symbol.Clock))
                }
                if (data.records.isEmpty() && !data.loading && data.error == null) {
                    add(WorkspaceRow(appString(R.string.ui_no_recent_activity), icon = Symbol.Clock))
                }
            }
        }
    }
}

internal fun watchProgress(position: Long?, duration: Long?): String {
    val elapsed = position?.let { android.text.format.DateUtils.formatElapsedTime(it / 1_000) }
        ?: return appString(R.string.watch_unknown_position)
    return if (duration == null) elapsed else appString(R.string.watch_progress, elapsed,
        android.text.format.DateUtils.formatElapsedTime(duration / 1_000))
}

private data class RowAnchor(
    val position: Int, val offset: Int, val fileId: String? = null, val groupKey: String? = null,
    val shelfKey: String? = null,
)
private data class WorkspaceScroll(val anchor: RowAnchor, val toolbarExpanded: Boolean, val grid: Boolean, val libraryLimit: Int)

private data class ScreenData(
    val location: WorkspaceLocation,
    val entries: List<CloudFile>,
    val records: List<org.json.JSONObject>,
    val account: DrawerAccountData?,
    val selected: Set<String>,
    val query: String,
    val loading: Boolean,
    val error: String?,
    val busy: String?,
    val showThumbnails: Boolean,
    val presentation: DrivePresentation,
    val coverRevision: Int,
    val startupPage: Page,
    val scanTotal: Int,
    val scanPending: Int,
    val syncingFolderIndex: Boolean,
    val hasDriveListing: Boolean,
    val taskTab: TaskTab?,
    val searchScope: DriveSearchScope?,
    val searchFilters: DriveSearchFilters?,
    val searchFiltersSupported: Boolean?,
    val searchStatus: DriveSearchStatus?,
    val fileReveal: FileReveal?,
    val driveOwner: String?,
    val localTransfers: List<LocalTransfer>,
    val savedVideoQueue: VideoQueue?,
    val watchRecords: List<WatchRecord>,
    val cachedWatchRecords: Boolean,
    val nextWatchPage: String?,
    val firstPage: LibraryHomePage?,
    val library: LibraryPresentation?,
    val libraryScanProgress: LibraryScanProgress?,
    val libraryFilter: Pair<LibraryCategory, MediaLabel?>,
    val libraryRandomSeed: Long?,
    val libraryTerm: String,
    val libraryBrowseSort: Pair<LibraryBrowseSort, Boolean>,
    val libraryNsfwOrganization: LibraryBrowsePresentation?,
    val libraryNsfwExpanded: Boolean,
    val libraryNsfwInWatching: Boolean,
    val libraryNsfwFilter: LibraryNsfwFilter,
)

internal data class WorkspaceRow(
    val title: String,
    val detail: String? = null,
    val icon: Symbol? = null,
    val section: Boolean = false,
    val selected: Boolean? = null,
    val onLongClick: (() -> Unit)? = null,
    val overflow: (() -> Unit)? = null,
    val thumbnail: PreviewFile? = null,
    val previewThumbnail: (() -> Unit)? = null,
    val tile: DriveTile? = null,
    val thumbnailBitmap: Bitmap? = null,
    val fileId: String? = null,
    val revealed: Boolean = false,
    val hasSelectedDescendants: Boolean = false,
    val toggleSelection: (() -> Boolean)? = null,
    val deferredDetail: (() -> String)? = null,
    val drag: ((View) -> Boolean)? = null,
    val libraryHero: LibraryHero? = null,
    val libraryPlaceholder: Boolean = false,
    val libraryShelf: LibraryEpisodeShelf? = null,
    val libraryGenre: LibraryGenreCard? = null,
    val groupKey: String? = null,
    val action: (() -> Unit)? = null,
) {
    val isRecoveryContent: Boolean get() = fileId != null || tile != null || libraryHero != null ||
        libraryGenre?.loading == false || libraryShelf?.cards?.any { !it.loading } == true

    fun displayDetail(): String? = detail ?: deferredDetail?.invoke()
}

internal class WorkspaceAdapter(
    private val scope: CoroutineScope,
    private val previews: CloudPreviews,
    private val covers: FolderCovers? = null,
    private val libraryShelfPositions: LruCache<String, Parcelable>? = null,
    private val onLibraryColors: ((LibraryHeroArtworkKey, LibraryDetailColors?) -> Unit)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var rows: List<WorkspaceRow> = emptyList()

    fun submit(value: List<WorkspaceRow>, incremental: Boolean = false) {
        val old = rows
        rows = value
        if (!incremental || old.isEmpty()) {
            notifyDataSetChanged()
            return
        }
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = value.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val before = old[oldItemPosition]
                val after = value[newItemPosition]
                if (before.groupKey != after.groupKey) return false
                return when {
                    before.libraryHero != null || after.libraryHero != null -> before.libraryHero != null && after.libraryHero != null
                    before.libraryShelf != null || after.libraryShelf != null ->
                        before.libraryShelf?.key == after.libraryShelf?.key
                    before.libraryGenre != null || after.libraryGenre != null ->
                        before.libraryGenre?.name == after.libraryGenre?.name
                    before.fileId != null || after.fileId != null -> before.fileId == after.fileId
                    else -> before.title == after.title && before.libraryPlaceholder == after.libraryPlaceholder &&
                        before.section == after.section
                }
            }
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                old[oldItemPosition] == value[newItemPosition] &&
                    hasDivider(old, oldItemPosition) == hasDivider(value, newItemPosition)
        }, false).dispatchUpdatesTo(this)
    }

    private fun hasDivider(items: List<WorkspaceRow>, position: Int) = !items[position].section &&
        position < items.lastIndex && !items[position + 1].section && items[position + 1].tile == null

    fun previewRows(start: Int): List<WorkspaceRow> {
        val first = start.coerceIn(0, rows.size)
        return rows.subList(first, (first + 40).coerceAtMost(rows.size)).map {
            // Previews are inert and use the existing icons without requesting any new images.
            val shelf = it.libraryShelf?.let { shelf ->
                shelf.copy(cards = shelf.cards.take(8).map { card ->
                    card.copy(still = null, preview = null, adultPoster = null,
                        genre = card.genre?.copy(posters = emptyList()))
                }, open = {}, options = null, all = null, toggle = null)
            }
            it.copy(onLongClick = null, overflow = null, thumbnail = null, previewThumbnail = null,
                thumbnailBitmap = null, tile = it.tile?.copy(cover = null, tmdbPoster = null, adultPoster = null),
                libraryHero = null, libraryShelf = shelf, libraryGenre = it.libraryGenre?.copy(posters = emptyList()),
                toggleSelection = null, drag = null, action = null)
        }
    }

    override fun getItemCount() = rows.size

    fun hasWorkspaceContent() = rows.any { it.isRecoveryContent }

    fun isTile(position: Int) = rows.getOrNull(position)?.let { it.tile != null || it.libraryGenre != null } == true

    fun groupKey(position: Int) = rows.getOrNull(position)?.groupKey

    fun shelfKey(position: Int) = rows.getOrNull(position)?.libraryShelf?.key

    override fun getItemViewType(position: Int) = when {
        rows[position].libraryGenre != null -> 5
        isTile(position) -> 1
        rows[position].libraryHero != null -> 2
        rows[position].libraryShelf != null -> 3
        rows[position].libraryPlaceholder -> 4
        else -> 0
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        when (viewType) {
            1 -> DriveTileHolder(parent.context, scope, previews, checkNotNull(covers))
            2 -> LibraryWorkHeroHolder(parent.context, scope, onLibraryColors)
            3 -> LibraryEpisodeShelfHolder(parent.context, scope, previews, libraryShelfPositions)
            4 -> LibraryMetadataPlaceholderHolder(parent.context)
            5 -> LibraryGenreHolder(parent.context, scope)
            else -> Holder(parent.context)
        }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        holder.itemView.setTag(R.id.workspace_list, row.fileId)
        when (holder) {
            is DriveTileHolder -> holder.bind(row)
            is LibraryWorkHeroHolder -> holder.bind(checkNotNull(row.libraryHero))
            is LibraryEpisodeShelfHolder -> holder.bind(checkNotNull(row.libraryShelf))
            is LibraryMetadataPlaceholderHolder -> holder.bind(row.title)
            is LibraryGenreHolder -> holder.bind(checkNotNull(row.libraryGenre), row.action ?: {})
            is Holder -> {
                holder.bind(row, hasDivider(rows, position), scope, previews)
            }
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is LibraryEpisodeShelfHolder) holder.rememberPosition()
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is DriveTileHolder -> holder.recycle()
            is LibraryWorkHeroHolder -> holder.recycle()
            is LibraryEpisodeShelfHolder -> holder.recycle()
            is LibraryGenreHolder -> holder.recycle()
            is Holder -> holder.recycle()
        }
    }

    class Holder(context: Context) : RecyclerView.ViewHolder(context.column().apply {
        layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }) {
        private val container = itemView as LinearLayout
        private val item = context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(62)
            setPaddingRelative(context.dp(19), context.dp(10), context.dp(9), context.dp(10))
        }
        private val iconFrame = FileThumbnailView(context)
        private val title = context.label()
        private val detail = context.label(size = 13f, secondary = true)
        private val check = AppCompatCheckBox(context).apply { isClickable = false; isFocusable = false }
        private val checkDrawable = check.buttonDrawable
        private val partialCheckDrawable by lazy { AppCompatResources.getDrawable(context, R.drawable.workspace_check_partial) }
        private val more = context.borderlessIconButton(Symbol.More)
        private val drag = context.borderlessIconButton(Symbol.Move)
        private val divider = View(context).apply {
            setBackgroundColor(context.themeColor(com.google.android.material.R.attr.colorOutlineVariant, 0x14555555))
        }
        init {
            val text = context.column()
            text.addFullWidth(title)
            text.addFullWidth(detail)
            item.addView(iconFrame, LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                marginEnd = context.dp(11)
            })
            item.addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            item.addView(check, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            item.addView(drag, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            item.addView(more, LinearLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize))
            container.addFullWidth(item)
            container.addView(divider, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(1)).apply {
                marginStart = context.dp(18)
                marginEnd = context.dp(18)
            })
        }

        fun recycle() = iconFrame.recycle()

        private fun showSelection(checked: Boolean, hasSelectedDescendants: Boolean) {
            val partial = hasSelectedDescendants && !checked
            val indicator = if (partial) partialCheckDrawable else checkDrawable
            if (check.buttonDrawable !== indicator) check.setButtonDrawable(indicator)
            check.isChecked = checked
            ViewCompat.setStateDescription(check, if (partial) check.context.getString(R.string.ui_cover_selected_descendants) else null)
        }

        fun bind(row: WorkspaceRow, hasDivider: Boolean, scope: CoroutineScope, previews: CloudPreviews) {
            val context = item.context
            val emphasis = context.themeColor(androidx.appcompat.R.attr.colorPrimary, title.currentTextColor)
            title.text = row.title
            title.textSize = if (row.section) 14f else 17f
            title.maxLines = if (row.section) 1 else 2
            title.ellipsize = TextUtils.TruncateAt.END
            title.setTypeface(null, if (row.section) Typeface.BOLD else Typeface.NORMAL)
            val description = row.displayDetail()
            detail.text = description.orEmpty()
            detail.showWhen(!description.isNullOrBlank())
            detail.maxLines = if (row.section) 1 else 2
            detail.ellipsize = TextUtils.TruncateAt.END
            val drawable = row.icon?.let { context.icon(it, emphasis) }
            iconFrame.bind(row.thumbnail, previews, scope, drawable, readyBitmap = row.thumbnailBitmap)
            iconFrame.showWhen(drawable != null || row.thumbnail != null || row.thumbnailBitmap != null)
            val preview = row.previewThumbnail
            iconFrame.contentDescription = preview?.let { appString(R.string.ui_preview_item, row.title) }
            iconFrame.setOnClickListener(preview?.let { View.OnClickListener { preview() } })
            iconFrame.setOnLongClickListener(if (preview != null && row.onLongClick != null) {
                View.OnLongClickListener { row.onLongClick.invoke(); true }
            } else null)
            iconFrame.isClickable = preview != null
            iconFrame.isFocusable = preview != null
            if (preview != null) iconFrame.selectableBackground(true) else iconFrame.background = null
            showSelection(row.selected == true, row.hasSelectedDescendants)
            check.showWhen(row.selected != null)
            val toggle = row.toggleSelection
            check.contentDescription = toggle?.let { context.getString(R.string.ui_select_named_item, row.title) }
            check.setOnClickListener(toggle?.let { View.OnClickListener { showSelection(toggle(), row.hasSelectedDescendants) } })
            check.isClickable = toggle != null
            check.isFocusable = toggle != null
            more.contentDescription = appString(R.string.ui_item_actions, row.title)
            more.showWhen(row.overflow != null)
            more.setOnClickListener(if (row.overflow != null) View.OnClickListener { row.overflow.invoke() } else null)
            drag.bindDriveDrag(row, item)
            divider.showWhen(hasDivider)
            item.minimumHeight = context.dp(if (row.section) 43 else 62)
            item.isSelected = row.selected == true
            item.isClickable = row.action != null
            item.setOnClickListener(if (row.action != null) View.OnClickListener { row.action.invoke() } else null)
            item.isFocusable = row.action != null
            item.setOnLongClickListener(if (row.onLongClick != null) View.OnLongClickListener { row.onLongClick.invoke(); true } else null)
            if (row.action != null) item.selectableBackground() else item.background = null
            item.isPressed = row.revealed
        }
    }
}
