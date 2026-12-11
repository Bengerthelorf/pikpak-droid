package com.snaix.pikpak.library.tmdb

import android.app.Dialog
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatSpinner
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.Choice
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.library.LibraryCategory
import com.snaix.pikpak.library.LibraryWork
import com.snaix.pikpak.library.label
import com.snaix.pikpak.library.ui.LibraryEpisodeCard
import com.snaix.pikpak.library.ui.LibraryEpisodeShelf
import com.snaix.pikpak.library.ui.LibraryShelfLayout
import com.snaix.pikpak.library.ui.artworkButton
import com.snaix.pikpak.settings.AppLanguages
import com.snaix.pikpak.settings.tmdbFailureText
import com.snaix.pikpak.ui.*
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.WorkspaceRow
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException

internal class TmdbLibraryActions(
    private val context: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    private val client get() = model.tmdbClient
    private enum class ArtworkSlot { Poster, Portrait, Backdrop }

    fun correctMatch() {
        val scope = model.libraryTmdbScope() ?: return
        val data = model.library ?: return
        val work = scope.route.libraryFileId?.let(data::workContaining) ?: return
        if (!model.tmdbCatalog.hasToken()) {
            actions.result(text(R.string.tmdb_correct_match), text(R.string.tmdb_enable_from_library))
            return
        }
        val match = data.tmdbMatch(work)
        val title = actions.textField(text(R.string.screen_title), normalizeTmdbTitle(work.title))
        val year = actions.textField(text(R.string.screen_year), (work.year ?: match?.year)?.toString().orEmpty(),
            InputType.TYPE_CLASS_NUMBER)
        val initial = data.tmdbIdentity(work)?.kind ?: work.tmdbQuery()?.kind ?: TmdbKind.Movie
        val kinds = listOf(text(R.string.screen_film), text(R.string.library_series))
        val kind = AppCompatSpinner(context).apply {
            id = View.generateViewId()
            minimumHeight = context.controlTouchSize
            adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, kinds) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    ((convertView as? AppCompatTextView) ?: parent.context.label().apply {
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        minimumHeight = context.controlTouchSize
                    }).apply { text = getItem(position) }
            }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(initial.ordinal)
        }
        val form = context.column().apply {
            addFullWidth(title.layout)
            addFullWidth(year.layout)
            addFullWidth(context.label(text(R.string.screen_type), 13f, secondary = true).apply {
                labelFor = kind.id
                setPaddingRelative(year.edit.paddingStart, context.dp(8), 0, 0)
            })
            addFullWidth(kind)
        }
        actions.editDialog(text(R.string.tmdb_correct_match), listOf(form), text(R.string.ui_search), listOf(title, year),
            valid = {
                normalizeTmdbTitle(title.value).isNotBlank() &&
                    (year.value.isBlank() || year.value.toIntOrNull()?.let { it in 1800..2199 } == true)
            }) {
            val selected = TmdbKind.entries.getOrNull(kind.selectedItemPosition) ?: initial
            val searchTitle = normalizeTmdbTitle(title.value)
            val searchYear = year.value.toIntOrNull()
            request(scope, text(R.string.tmdb_correct_match)) {
                val matches = client.search(model.libraryTmdbToken(scope), selected, searchTitle, searchYear, scope.language)
                requireCurrent(scope)
                if (matches.isEmpty()) {
                    actions.result(text(R.string.tmdb_correct_match), text(R.string.tmdb_match_empty))
                } else actions.choices(text(R.string.tmdb_correct_match), matches.map { candidate ->
                    val otherTitle = candidate.originalTitle?.takeUnless { it == candidate.title }
                    Choice(candidate.title, Symbol.Movie,
                        listOfNotNull(candidate.year?.toString(), otherTitle, candidate.overview.take(100).takeIf(String::isNotBlank))
                            .joinToString(" · "), selected = candidate.identity == match?.identity) {
                        if (model.libraryTmdbCurrent(scope)) actions.confirm(text(R.string.tmdb_correct_match),
                            text(R.string.tmdb_match_use, candidate.title), text(R.string.ui_save)) {
                            request(scope, text(R.string.tmdb_correct_match)) { model.correctLibraryMatch(scope, candidate) }
                        }
                    }
                })
            }
        }
    }

    fun changeArtwork() {
        val scope = model.libraryTmdbScope() ?: return
        val data = model.library ?: return
        val work = scope.route.libraryFileId?.let(data::workContaining) ?: return
        val identity = data.tmdbIdentity(work) ?: return
        val chosen = data.artwork(work)
        actions.choices(text(R.string.tmdb_change_artwork), listOf(
            Choice(text(R.string.tmdb_choose_poster), Symbol.Image, opensSubmenu = true) {
                chooseArtwork(scope, identity, data.tmdbMatch(work), chosen, ArtworkSlot.Poster)
            },
            Choice(text(R.string.tmdb_choose_hero), Symbol.Image, opensSubmenu = true) {
                chooseArtwork(scope, identity, data.tmdbMatch(work), chosen, ArtworkSlot.Portrait)
            },
            Choice(text(R.string.tmdb_choose_backdrop), Symbol.Image, opensSubmenu = true) {
                chooseArtwork(scope, identity, data.tmdbMatch(work), chosen, ArtworkSlot.Backdrop)
            },
        ) + if (chosen != TmdbWorkArtwork()) listOf(Choice(text(R.string.tmdb_reset_artwork), Symbol.Refresh) {
            request(scope, text(R.string.tmdb_change_artwork)) { model.chooseLibraryArtwork(scope, identity, TmdbWorkArtwork()) }
        }) else emptyList())
    }

    private fun chooseArtwork(scope: CloudModel.LibraryTmdbScope, identity: TmdbIdentity, match: TmdbWork?,
                              chosen: TmdbWorkArtwork, slot: ArtworkSlot) {
        val title = text(when (slot) {
            ArtworkSlot.Poster -> R.string.tmdb_choose_poster
            ArtworkSlot.Portrait -> R.string.tmdb_choose_hero
            ArtworkSlot.Backdrop -> R.string.tmdb_choose_backdrop
        })
        val selected = if (slot == ArtworkSlot.Poster) chosen.poster else chosen.hero
        fun show(artwork: TmdbGallery) {
            val choices = when (slot) {
                ArtworkSlot.Backdrop -> (listOfNotNull(match?.backdrop, selected?.takeIf { it.type == TmdbArt.Backdrop }?.path)
                    + artwork.backdrops).distinct().map { TmdbArtChoice(it, TmdbArt.Backdrop) }
                else -> (listOfNotNull(match?.poster, selected?.takeIf { it.type == TmdbArt.Poster }?.path)
                    + artwork.posters).distinct().map { TmdbArtChoice(it, TmdbArt.Poster) }
            }
            if (choices.isEmpty()) {
                actions.result(title, text(R.string.tmdb_no_images))
                return
            }
            gallery(scope, title, choices, choices.indexOf(selected).coerceAtLeast(0), select = { image ->
                request(scope, title) {
                    val update = if (slot == ArtworkSlot.Poster) chosen.copy(poster = image) else chosen.copy(hero = image)
                    model.chooseLibraryArtwork(scope, identity, update)
                }
            })
        }

        val existing = model.libraryRichDetails?.takeIf { it.identity == identity }?.gallery
        val available = if (slot == ArtworkSlot.Backdrop) existing?.backdrops else existing?.posters
        if (existing != null && !available.isNullOrEmpty()) {
            show(existing)
            return
        }
        request(scope, title) {
            val gallery = model.libraryTmdbDocument(scope, "images-${identity.key}",
                fetch = { client.workImages(it, identity, scope.language) },
                parse = {
                    require(it.optInt("id") == identity.id)
                    TmdbGallery.from(it)
                })
            show(gallery)
        }
    }

    fun rows(scope: CloudModel.LibraryTmdbScope, work: TmdbWork?, rich: TmdbDetails?): List<WorkspaceRow> = buildList {
        if (rich == null || !model.tmdbCatalog.hasToken()) return@buildList
        val owner = scope.access.owner
        fun people(title: Int, credits: List<TmdbPersonCredit>) {
            if (credits.isEmpty()) return
            val content = credits.associateBy { it.id.toString() }
            val cards = credits.map { person ->
                val jobs = person.jobs.map { job ->
                    text(when (job) {
                        TmdbCreditJob.Creator -> R.string.tmdb_credit_creator
                        TmdbCreditJob.Director -> R.string.tmdb_credit_director
                        TmdbCreditJob.Writer -> R.string.tmdb_credit_writer
                    })
                }
                val roles = person.characters.takeIf { it.isNotEmpty() }?.let {
                    text(R.string.tmdb_performs, it.joinToString(" / "))
                }
                LibraryEpisodeCard(person.id.toString(), person.name, (jobs + listOfNotNull(roles)).joinToString(" · "),
                    person.profile?.let { path -> TmdbPoster(owner, path, client, TmdbArt.Profile) }, null, null, null)
            }
            add(WorkspaceRow(text(title), libraryShelf = LibraryEpisodeShelf(
                key = "${rich.identity.key}:$title", cards = cards, open = { id ->
                    content[id]?.let { person(scope, it) }
                }, title = text(title), layout = LibraryShelfLayout.Person,
            )))
        }

        people(R.string.tmdb_crew, rich.leadCredits)
        people(R.string.tmdb_cast, rich.cast)
        fun images(title: Int, paths: List<String>, type: TmdbArt, style: LibraryShelfLayout) {
            val values = paths.map { TmdbArtChoice(it, type) }
            if (values.isEmpty()) return
            val cards = values.mapIndexed { index, image ->
                LibraryEpisodeCard(index.toString(), "", "", image.poster(owner, client), null, null, null,
                    accessibilityLabel = text(R.string.tmdb_gallery_page, index + 1, values.size))
            }
            add(WorkspaceRow(text(title), libraryShelf = LibraryEpisodeShelf(
                key = "${rich.identity.key}:$title", cards = cards, open = { index ->
                    gallery(scope, text(title), values, index.toInt())
                }, title = text(title), layout = style,
            )))
        }
        images(R.string.tmdb_posters, (listOfNotNull(work?.poster) + rich.gallery.posters).distinct(), TmdbArt.Poster,
            LibraryShelfLayout.Portrait)
        images(R.string.tmdb_backdrops, (listOfNotNull(work?.backdrop) + rich.gallery.backdrops).distinct(), TmdbArt.Backdrop,
            LibraryShelfLayout.Landscape)

        val info = extraInfo(rich)
        if (info.isNotEmpty()) add(WorkspaceRow(text(R.string.tmdb_more_information), icon = Symbol.Info, action = {
            if (model.libraryTmdbCurrent(scope)) actions.result(text(R.string.tmdb_more_information), info.joinToString("\n\n"))
        }))
    }

    fun headline(details: TmdbDetails?, work: LibraryWork, match: TmdbWork?, category: LibraryCategory): String {
        val date = details?.date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale()))
            ?: (work.year ?: match?.year)?.toString()
        val length = (details?.runtimeMinutes ?: match?.runtimeMinutes)
            ?.let { text(R.string.library_runtime_minutes, it) }
        val genre = (details?.genres ?: match?.genres).orEmpty().take(3).joinToString(" / ").ifBlank { text(category.label) }
        val score = details?.score?.let { text(R.string.tmdb_work_score, it) }
        val summary = listOfNotNull(score, date, length).joinToString(" · ")
        return listOf(summary, genre).filter(String::isNotBlank).joinToString(if (details == null) " · " else "\n")
    }

    private fun extraInfo(details: TmdbDetails): List<String> = buildList {
        fun addValue(label: Int, value: String?) {
            if (!value.isNullOrBlank()) add(text(label, value))
        }
        val language = locale()
        addValue(R.string.tmdb_original_title, details.originalTitle)
        details.votes?.let { add(text(R.string.tmdb_work_votes, it)) }
        addValue(R.string.tmdb_original_language, details.originalLanguage?.let { Locale.forLanguageTag(it).getDisplayLanguage(language) })
        addValue(R.string.tmdb_countries, details.countries.joinToString(" · ") { tmdbRegionName(it, language) })
        addValue(R.string.tmdb_studios, details.studios.joinToString(" · "))
        addValue(R.string.tmdb_networks, details.networks.joinToString(" · "))
        addValue(R.string.tmdb_work_status, details.status)
        val primaryRegion = language.country.ifBlank { if (language.language == "zh") "CN" else "US" }
        val rating = details.certifications.firstOrNull { it.region == primaryRegion }
            ?: details.certifications.firstOrNull { it.region == "US" }
            ?: details.certifications.firstOrNull()
        rating?.let { add(text(R.string.tmdb_certification, tmdbRegionName(it.region, language), it.value)) }
    }

    fun episodeImages(scope: CloudModel.LibraryTmdbScope, identity: TmdbIdentity, season: Int,
                      episode: Int, fallback: String?) {
        val label = text(R.string.tmdb_episode_images)
        request(scope, label) {
            val paths = model.libraryTmdbDocument(scope, "episode-${identity.key}:$season:$episode",
                fetch = { client.episodeImages(it, identity, season, episode) },
                parse = { tmdbImagePaths(it, "stills").ifEmpty { tmdbImagePaths(it, "backdrops") } })
            val images = (listOfNotNull(fallback) + paths).distinct().map { TmdbArtChoice(it, TmdbArt.Still) }
            if (images.isEmpty()) actions.result(label, text(R.string.tmdb_no_images))
            else gallery(scope, label, images, 0)
        }
    }

    private fun person(scope: CloudModel.LibraryTmdbScope, credit: TmdbPersonCredit) {
        request(scope, credit.name) {
            val person = model.libraryTmdbDocument(scope, "person-${credit.id}",
                fetch = { client.person(it, credit.id, scope.language) }, parse = { TmdbPerson.from(credit.id, it) })
            requireCurrent(scope)
            val scopeForImage = context.lifecycleScope
            val body = context.column().apply {
                setPadding(context.dp(24), context.dp(8), context.dp(24), context.dp(16))
                (person.profile ?: credit.profile)?.let { path ->
                    val portrait = TmdbPosterView(context, scopeForImage)
                    portrait.bind(TmdbPoster(scope.access.owner, path, client, TmdbArt.Profile))
                    addView(portrait, LinearLayout.LayoutParams(context.dp(88), context.dp(116)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        bottomMargin = context.dp(12)
                    })
                }
                fun paragraph(value: String) = addFullWidth(context.label(value, 15f).apply {
                    setTextIsSelectable(true)
                    setPadding(0, context.dp(6), 0, context.dp(6))
                })
                person.profession?.let { paragraph(it) }
                person.birthday?.let { paragraph(text(R.string.tmdb_birth_date, it.toString())) }
                person.deathday?.let { paragraph(text(R.string.tmdb_death_date, it.toString())) }
                person.birthplace?.let { paragraph(text(R.string.tmdb_birthplace, it)) }
                person.biography?.let { paragraph(it) }
                if (person.knownFor.isNotEmpty()) {
                    addFullWidth(context.label(text(R.string.tmdb_representative_works), 17f).apply {
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    })
                    paragraph(person.knownFor.joinToString("\n"))
                }
            }
            val scroll = ScrollView(context).apply { addView(body) }
            actions.show(AlertDialog.Builder(context).setTitle(person.name).setView(scroll)
                .setPositiveButton(R.string.ui_done, null).create())
        }
    }

    private fun request(scope: CloudModel.LibraryTmdbScope, title: String, block: suspend () -> Unit) {
        if (!model.libraryTmdbCurrent(scope)) return
        val progress = context.pendingDialog(title, text(R.string.tmdb_loading_details))
        actions.show(progress)
        val task = model.launchLibraryTmdb(scope) {
            try {
                requireCurrent(scope)
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (model.libraryTmdbCurrent(scope) && !context.isDestroyed) actions.result(title, text(tmdbFailureText(error)))
            } finally {
                progress.dismiss()
            }
        }
        if (task == null) progress.dismiss()
        progress.setOnCancelListener { task?.cancel() }
    }

    private fun gallery(scope: CloudModel.LibraryTmdbScope, title: String, images: List<TmdbArtChoice>,
                        start: Int, select: ((TmdbArtChoice) -> Unit)? = null) {
        if (!model.libraryTmdbCurrent(scope) || images.isEmpty() || context.isDestroyed) return
        val dialog = Dialog(context, androidx.appcompat.R.style.Theme_AppCompat_DayNight_NoActionBar)
        val layout = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
        val snap = PagerSnapHelper()
        val count = context.label(size = 14f).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setShadowLayer(context.dp(4).toFloat(), 0f, 1f, Color.BLACK)
            setPadding(0, context.dp(12), 0, context.dp(16))
            visibility = if (images.size > 1) View.VISIBLE else View.GONE
        }
        val close = context.artworkButton(Symbol.Exit, R.string.ui_close) { dialog.dismiss() }
        val pager = RecyclerView(context).apply {
            layoutManager = layout
            setItemViewCacheSize(0) // Recycle off-screen original bitmaps instead of retaining several large pages.
            adapter = GalleryAdapter(images, scope.access.owner)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            snap.attachToRecyclerView(this)
        }
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            ViewCompat.setAccessibilityPaneTitle(this, title)
            addView(pager, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(close, FrameLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize, Gravity.TOP or Gravity.END).apply {
                topMargin = context.dp(8)
                marginEnd = context.dp(8)
            })
            val footer = context.column().apply {
                addFullWidth(count)
                if (select != null) addFullWidth(context.button(text(R.string.tmdb_use_image)) {
                    val preview = snap.findSnapView(layout) as? TmdbPosterView ?: return@button
                    val selected = images.getOrNull(layout.getPosition(preview)) ?: return@button
                    if (preview.renderedPoster?.path == selected.path && model.libraryTmdbCurrent(scope)) select(selected)
                    else android.widget.Toast.makeText(context, R.string.tmdb_image_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                })
            }
            addView(footer, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsetsCompat.CONSUMED
        }
        fun updateCount(position: Int) { count.text = text(R.string.tmdb_gallery_page, position + 1, images.size) }
        pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) snap.findSnapView(layout)?.let { updateCount(layout.getPosition(it)) }
            }
        })
        layout.scrollToPosition(start)
        updateCount(start)
        dialog.setContentView(root)
        actions.show(dialog)
        dialog.window?.apply {
            setLayout(MATCH_PARENT, MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, root).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
            ViewCompat.requestApplyInsets(root)
        }
    }

    private inner class GalleryAdapter(private val images: List<TmdbArtChoice>, private val owner: String) :
        RecyclerView.Adapter<GalleryPage>() {
        override fun getItemCount() = images.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = GalleryPage(
            TmdbPosterView(context, context.lifecycleScope, gallery = true).apply {
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            })
        override fun onBindViewHolder(holder: GalleryPage, position: Int) {
            holder.art.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            holder.art.contentDescription = text(R.string.tmdb_gallery_page, position + 1, images.size)
            holder.art.bind(images[position].poster(owner, client))
        }
        override fun onViewRecycled(holder: GalleryPage) = holder.art.bind(null)
    }

    private class GalleryPage(val art: TmdbPosterView) : RecyclerView.ViewHolder(art)

    private fun requireCurrent(scope: CloudModel.LibraryTmdbScope) {
        if (!model.libraryTmdbCurrent(scope) || context.isFinishing || context.isDestroyed) throw CancellationException()
    }

    private fun locale(): Locale = AppLanguages.locale
    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
}
