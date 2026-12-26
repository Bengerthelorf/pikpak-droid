package com.snaix.pikpak

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.library.LibraryCategory
import com.snaix.pikpak.library.LibraryFormatResult
import com.snaix.pikpak.library.LibraryOriginalFormats
import com.snaix.pikpak.library.LibraryPresentation
import com.snaix.pikpak.library.tmdb.TmdbDetails
import com.snaix.pikpak.library.tmdb.TmdbEpisode
import com.snaix.pikpak.library.ui.LibraryDetailLayout
import com.snaix.pikpak.player.MiniPlayerHostActivity
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.icon
import com.snaix.pikpak.ui.symbol
import com.snaix.pikpak.workspace.WorkspaceAdapter
import com.snaix.pikpak.workspace.WorkspaceRow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class LibraryDetailActivity : MiniPlayerHostActivity() {
    private data class Details(
        val library: LibraryPresentation?,
        val season: Int?,
        val episodes: Map<Int, TmdbEpisode>,
        val format: LibraryFormatResult?,
        val tmdb: TmdbDetails?,
        val metadataLoading: Boolean,
        val adultCover: Bitmap?,
        val adultArtworkLoading: Boolean,
        val thumbnails: Boolean,
        val loading: Boolean,
        val busy: String?,
        val error: String?,
    )

    private var request: LibraryWindow? = null
    private var restoring: Bundle? = null
    private lateinit var actions: CloudActions
    private lateinit var detail: LibraryDetailLayout
    private lateinit var list: RecyclerView
    private lateinit var rows: WorkspaceAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        restoring = LibraryWindow.pendingState(savedInstanceState)
        LibraryWindow.attach(this, restoring, detail = true) { launch ->
            showDetail(launch, restoring)
            restoring = null
        }
    }

    private var restoredScroll: android.os.Parcelable? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        restoring?.let(outState::putAll)
        request?.save(outState)
        if (::list.isInitialized) outState.putParcelable("detailScroll", restoredScroll ?: list.layoutManager?.onSaveInstanceState())
    }

    private fun showDetail(launch: LibraryWindow, saved: Bundle?) {
        @Suppress("DEPRECATION")
        restoredScroll = saved?.getParcelable("detailScroll")
        request = launch
        val model = launch.model
        actions = CloudActions(this, model)
        val cancelPlayback = object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = model.cancelOpening()
        }
        onBackPressedDispatcher.addCallback(this, cancelPlayback)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.observe { model.openingPlayback && launch.isCurrent() }.collect { cancelPlayback.isEnabled = it }
            }
        }
        detail = LibraryDetailLayout(this, onBackPressedDispatcher::onBackPressed, ::showOptions)
        detail.setPageTitle(launch.route.title)
        rows = WorkspaceAdapter(lifecycleScope, model.previews, model.folderCovers, onLibraryColors = { key, colors ->
            if (launch.isCurrent() && key.fileId == launch.route.libraryFileId && !appLocked) {
                detail.setArtworkColors(key, colors)
                detail.updateHeader(list)
            }
        })
        list = (layoutInflater.inflate(R.layout.workspace_list, detail, false) as RecyclerView).apply {
            layoutManager = LinearLayoutManager(this@LibraryDetailActivity)
            adapter = rows
            itemAnimator = null
            isVerticalScrollBarEnabled = false
            seslSetFastScrollerEnabled(true)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = detail.updateHeader(recyclerView, dy)
            })
        }
        detail.show(list)
        setContentView(detail)
        afterAppUnlock { bind(launch) }
    }

    private fun bind(launch: LibraryWindow) {
        val model = launch.model
        val fileId = checkNotNull(launch.route.libraryFileId)
        fun snapshot() = Details((model.library ?: model.firstLibraryDetail)?.takeIf { it.owner == launch.access.owner }, model.librarySeason,
            model.libraryEpisodes, model.libraryFormat, model.libraryRichDetails,
            model.libraryRichLoading || model.libraryMatchLoading, model.libraryAdultCover,
            model.libraryAdultArtworkLoading, model.showThumbnails, model.loading, model.busy, model.loadError)
        var displayed: Pair<Details, Int>? = null
        var lastFormat: LibraryFormatResult? = null
        var stillsExpanded = false
        fun render(data: Details, formatRevision: Int) {
            if (!launch.isCurrent()) return
            val next = data to formatRevision
            if (displayed == next) return
            displayed = next
            // The shared model clears its format when opening related results. Keep this
            // window's labels until refreshed. detailRows checks the account, file and version.
            data.format?.takeIf { it.target.route === launch.route }?.let { lastFormat = it }
            val items = actions.library.detailRows(data.library, fileId, data.season, data.episodes, lastFormat,
                data.tmdb, data.metadataLoading, data.loading, data.thumbnails, data.adultCover, stillsExpanded) {
                    if (launch.isCurrent() && !appLocked) {
                        stillsExpanded = !stillsExpanded
                        displayed = null
                        render(snapshot(), LibraryOriginalFormats.changes.value)
                    }
                }
            val hero = items.firstOrNull()?.libraryHero
            val adultMatch = data.library?.let { library -> library.workContaining(fileId)?.let(library::adultMetadata) }
            detail.expectArtwork(hero?.artworkKey)
            detail.bindHeader(hero)
            WindowCompat.getInsetsController(window, detail).isAppearanceLightStatusBars =
                hero?.hasArtwork == false && (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
            detail.showLoading(data.busy ?: when {
                data.adultArtworkLoading -> getText(R.string.library_adult_artwork_loading)
                data.metadataLoading && adultMatch == null -> getText(R.string.library_metadata_loading_match)
                hero == null && data.loading -> getText(R.string.library_loading)
                else -> null
            })
            val error = data.error?.let { WorkspaceRow(it, icon = Symbol.Info, action = actions::refresh) }
            rows.submit(when {
                error == null -> items
                hero == null -> listOf(error)
                else -> listOf(items.first(), error) + items.drop(1)
            }, incremental = true)
            if (hero != null && !data.loading) restoredScroll?.let {
                list.layoutManager?.onRestoreInstanceState(it)
                restoredScroll = null
            }
            detail.updateHeader(list)
        }
        val formatChanges = LibraryOriginalFormats.changes
        render(snapshot(), formatChanges.value)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.observe { if (launch.containsCurrentRoute()) snapshot() else null }
                    .combine(formatChanges) { data, revision -> data to revision }
                    .collect { (state, revision) -> if (state == null) finish() else render(state, revision) }
            }
        }
        actions.observeNotices(launch::isCurrent)
    }

    private fun showOptions(anchor: View) {
        val launch = request?.takeIf { it.isCurrent() } ?: return
        val model = launch.model
        val library = actions.library
        PopupMenu(this, anchor, Gravity.END).apply {
            fun option(title: Int, symbol: Symbol, action: () -> Unit) {
                menu.add(title).apply {
                    icon = this@LibraryDetailActivity.icon(symbol)
                    setOnMenuItemClickListener {
                        if (launch.isCurrent() && !appLocked) action()
                        true
                    }
                }
            }
            val data = model.library
            val work = launch.route.libraryFileId?.let { data?.workContaining(it) }
            if (work != null && (work.local != null || data?.categoryOf(work) == LibraryCategory.Unclassified)) {
                option(R.string.library_edit_local, Symbol.Rename, library::editLocal)
            }
            if (work != null && work.local == null && work.metadata.automatic && data != null) {
                val skipped = model.skipsMetadata(data.owner, work)
                option(if (skipped) R.string.match_resume else R.string.match_skip, Symbol.ViewOptions) {
                    model.setSkipMetadata(work, !skipped)
                }
            }
            if (work != null && data?.tmdbIdentity(work) != null) {
                option(R.string.library_change_category, Symbol.Tag, library::changeCategory)
            }
            if (work?.local == null && model.libraryTmdbScope() != null && model.libraryMetaTubeMatch?.automatic != false) {
                option(R.string.tmdb_correct_match, Symbol.Rename, library::correctTmdbMatch)
                if (library.canChangeTmdbArtwork()) option(R.string.tmdb_change_artwork, Symbol.Image, library::changeTmdbArtwork)
            }
            if (work?.local == null && model.libraryMetaTubeScope() != null) {
                option(R.string.metatube_match, Symbol.Search, library.metaTube::match)
                if (model.libraryMetaTubeMatch != null) {
                    option(R.string.metatube_remove_match, Symbol.Trash, library.metaTube::remove)
                }
            }
            option(R.string.ui_refresh, Symbol.Refresh, actions::refresh)
            show()
        }
    }

    override fun onAppLocked() {
        super.onAppLocked()
        if (::actions.isInitialized) actions.dismissDialogs()
    }

    override fun onPause() {
        if (isFinishing) releaseRoute()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) releaseRoute()
        if (::list.isInitialized) list.adapter = null
        if (::actions.isInitialized) actions.dismissDialogs()
        super.onDestroy()
    }

    private fun releaseRoute() {
        val launch = request ?: return
        request = null
        launch.release()
    }

    companion object {
        internal fun hasActiveRoute() = LibraryWindow.hasDetail()
    }
}
