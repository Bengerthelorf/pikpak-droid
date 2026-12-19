package com.snaix.pikpak

import android.app.KeyguardManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.snaix.pikpak.account.AccountProfile
import com.snaix.pikpak.account.appPrivacy
import com.snaix.pikpak.library.tmdb.TmdbCatalog
import com.snaix.pikpak.library.ui.libraryProgressValue
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.player.WatchRecord
import com.snaix.pikpak.player.elapsedPlaybackTime
import com.snaix.pikpak.transfer.TransferHistory
import com.snaix.pikpak.workspace.WidgetLibrary
import com.snaix.pikpak.workspace.WidgetPlayback
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** The launcher receives an opaque grant. Its account and file stay in app-private storage. */
internal class WidgetRoutes(context: Context) {
    private val prefs = context.getSharedPreferences("widget_playback_routes", Context.MODE_PRIVATE)

    private data class Grant(val account: String, val scope: String, val keys: Map<String, String>)

    private fun read(id: Int): Grant? = runCatching {
        val value = JSONObject(prefs.getString(id.toString(), null) ?: return null)
        val keys = value.getJSONObject("keys")
        Grant(value.getString("account"), value.getString("scope"), keys.keys().asSequence()
            .associateWith { keys.getString(it) })
    }.getOrNull()

    fun update(id: Int, profile: AccountProfile, files: Set<String>): Map<String, String> {
        val old = read(id)
        val known = old?.takeIf { it.account == profile.id && it.scope == profile.dataScope }?.keys.orEmpty()
        val next = files.associateWith { known[it] ?: UUID.randomUUID().toString() }
        if (next.isEmpty()) drop(id)
        else if (next != known) prefs.edit().putString(id.toString(), JSONObject()
            .put("account", profile.id).put("scope", profile.dataScope).put("keys", JSONObject(next)).toString()).apply()
        return next
    }

    fun verify(id: Int, key: String, profile: AccountProfile): String? =
        read(id)?.takeIf { it.account == profile.id && it.scope == profile.dataScope }
            ?.keys?.entries?.firstOrNull { it.value == key }?.key

    fun drop(id: Int) { if (prefs.contains(id.toString())) prefs.edit().remove(id.toString()).apply() }
    fun clear() { if (prefs.all.isNotEmpty()) prefs.edit().clear().apply() }
}

class WorkspaceWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = render(context, manager, ids)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) =
        render(context, manager, intArrayOf(id))

    private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val result = goAsync()
        val app = context.applicationContext as DroidApplication
        WorkspaceWidget.update(app, manager, ids).invokeOnCompletion { result.finish() }
    }

    override fun onDeleted(context: Context, ids: IntArray) = ids.forEach(WidgetRoutes(context)::drop)
    override fun onDisabled(context: Context) = WidgetRoutes(context).clear()
}

internal object WorkspaceWidget {
    const val ACTION = "com.snaix.pikpak.OPEN_WIDGET"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: Job? = null
    private const val EXPANDED_HEIGHT = 202f
    private const val MIN_WIDTH = 216f
    private const val SAMSUNG_ROWS = "semAppWidgetRowSpan"

    fun preview(context: Context) = RemoteViews(context.packageName, R.layout.workspace_widget_preview)

    fun publishPreview(context: Context) {
        if (Build.VERSION.SDK_INT < 35) return
        scope.launch(Dispatchers.IO) {
            // Static XML and the bundled bitmap remain available if the host declines the preview.
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                val provider = ComponentName(context, WorkspaceWidgetProvider::class.java)
                val home = android.appwidget.AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN
                val info = manager.getInstalledProvidersForPackage(context.packageName, android.os.Process.myUserHandle())
                    .firstOrNull { it.provider == provider } ?: return@launch
                if (info.generatedPreviewCategories and home == 0) manager.setWidgetPreview(provider, home, preview(context))
            }
        }
    }

    fun refresh(context: Context, screenOff: Boolean = false) {
        val app = context.applicationContext as? DroidApplication ?: return
        update(app, AppWidgetManager.getInstance(app), intArrayOf(), screenOff)
    }

    fun update(app: DroidApplication, manager: AppWidgetManager, changed: IntArray, screenOff: Boolean = false): Job {
        pending?.cancel()
        return scope.launch {
            // Skip the redundant main-thread lookup on every session update. Lock and
            // screen-off events still redact immediately before returning to the caller.
            val provider = ComponentName(app, WorkspaceWidgetProvider::class.java)
            val installed = if (screenOff || app.appPrivacy.state.value.locked) manager.getAppWidgetIds(provider)
                else withContext(Dispatchers.IO) { manager.getAppWidgetIds(provider) }
            val ids = (changed.toList() + installed.toList()).distinct()
            val routes = WidgetRoutes(app)
            if (ids.isEmpty()) {
                routes.clear()
                return@launch
            }
            fun locked() = screenOff || app.appPrivacy.state.value.locked ||
                app.getSystemService(KeyguardManager::class.java).isDeviceLocked ||
                !app.getSystemService(PowerManager::class.java).isInteractive
            fun publishEmpty(label: Int) {
                routes.clear()
                for (id in ids) publish(app, manager, id, emptyList(), emptyMap(), label)
            }
            if (locked()) {
                publishEmpty(R.string.widget_unlock)
                return@launch
            }
            val model = app.activeCloudModel
            val access = model?.playbackAccess()
            // An app started by a widget click may be restoring the same account.
            // Keep the previously issued grants until that restoration is verified.
            if (model?.starting == true) return@launch
            if (model != null && access?.stamp == null) {
                publishEmpty(R.string.widget_open_app)
                return@launch
            }
            val epoch = app.appPrivacy.accessEpoch
            val tmdbRevision = TmdbCatalog.revision.value
            val library = WidgetLibrary(app)
            val loaded = withContext(Dispatchers.IO) {
                val profile = if (model != null) access?.stamp?.account else {
                    runCatching { app.accounts.selectedProfile() }.getOrNull()
                        ?.takeIf { it.dataScope == TransferHistory(app).verifiedAccountScope() }
                }
                profile?.let { it to runCatching { library.cards(it) }.getOrDefault(emptyList()) }
            }
            fun current() = epoch == app.appPrivacy.accessEpoch && !locked() &&
                app.activeCloudModel === model && model?.playbackAccess() == access && TmdbCatalog.revision.value == tmdbRevision
            if (!current()) return@launch
            if (loaded == null) {
                publishEmpty(R.string.widget_open_app)
                return@launch
            }
            val (profile, cards) = loaded
            val files = cards.mapTo(mutableSetOf()) { it.file.id }
            fun publishCards(displayed: List<WidgetPlayback>) {
                val live = manager.getAppWidgetIds(ComponentName(app, WorkspaceWidgetProvider::class.java)).toSet()
                for (id in ids.intersect(live)) {
                    val keys = routes.update(id, profile, files)
                    publish(app, manager, id, displayed, keys, R.string.widget_no_resume)
                }
            }
            publishCards(cards)
            if (cards.none { it.missingPoster != null }) return@launch
            // Show playback controls before requesting the artwork for the already-matched items.
            val updated = withTimeoutOrNull(4800) {
                coroutineScope {
                    cards.mapIndexed { index, card -> async(Dispatchers.IO) { library.loadPoster(card, featured = index == 0) } }.awaitAll()
                }
            }
            if (updated != null && updated != cards && current()) publishCards(updated)
        }.also { pending = it }
    }

    private fun publish(context: Context, manager: AppWidgetManager, id: Int,
                        cards: List<WidgetPlayback>, keys: Map<String, String>, placeholder: Int) {
        val options = manager.getAppWidgetOptions(id)
        val samsungLayout = samsungExpanded(options)
        if (samsungLayout != null) {
            // One UI can report a 4×2 widget as taller than the generic expanded breakpoint.
            manager.updateAppWidget(id, views(context, id, cards, keys, placeholder, samsungLayout))
            return
        }
        val compact = views(context, id, cards, keys, placeholder, expanded = false)
        val large = views(context, id, cards, keys, placeholder, expanded = true)
        val remote = if (Build.VERSION.SDK_INT >= 31) {
            RemoteViews(mapOf(SizeF(MIN_WIDTH, 108f) to compact, SizeF(MIN_WIDTH, EXPANDED_HEIGHT) to large))
        } else {
            fun atHeight(option: String) = if (options.getInt(option) >= EXPANDED_HEIGHT) large else compact
            RemoteViews(atHeight(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT), atHeight(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT))
        }
        manager.updateAppWidget(id, remote)
    }

    internal fun samsungExpanded(options: Bundle): Boolean? =
        options.getInt(SAMSUNG_ROWS).takeIf { it > 0 }?.let { it >= 4 }

    private data class Row(val root: Int, val artwork: Int, val title: Int, val progress: Int)

    private val secondary = listOf(
        Row(R.id.widget_entry_one, R.id.widget_entry_one_artwork, R.id.widget_entry_one_title, R.id.widget_entry_one_progress),
        Row(R.id.widget_entry_two, R.id.widget_entry_two_artwork, R.id.widget_entry_two_title, R.id.widget_entry_two_progress),
    )

    fun views(context: Context, id: Int, cards: List<WidgetPlayback>, keys: Map<String, String>,
              placeholder: Int, expanded: Boolean): RemoteViews {
        val layout = if (expanded) R.layout.workspace_widget_large else R.layout.workspace_widget
        return RemoteViews(context.packageName, layout).apply {
            val featured = cards.firstOrNull()
            setOnClickPendingIntent(R.id.widget_placeholder, pending(context, id, null))
            setTextViewText(R.id.widget_placeholder, context.getText(placeholder))
            setViewVisibility(R.id.widget_placeholder, if (featured == null) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_content, if (featured != null) View.VISIBLE else View.GONE)
            val more = cards.drop(1).take(2)
            if (expanded) setViewVisibility(R.id.widget_entries, if (more.isNotEmpty()) View.VISIBLE else View.GONE)
            if (featured == null) {
                setImageViewBitmap(R.id.widget_artwork, null)
                setTextViewText(R.id.widget_title, "")
                setTextViewText(R.id.widget_meta, "")
                setTextViewText(R.id.widget_time, "")
                setContentDescription(R.id.widget_play, null)
                setOnClickPendingIntent(R.id.widget_play, null)
            } else {
                setImageViewBitmap(R.id.widget_artwork, featured.artwork)
                setViewVisibility(R.id.widget_artwork, View.VISIBLE)
                setTextViewText(R.id.widget_title, featured.title)
                setTextViewText(R.id.widget_meta, featured.subtitle)
                setViewVisibility(R.id.widget_meta, if (featured.subtitle != null) View.VISIBLE else View.GONE)
                val position = elapsedPlaybackTime(featured.record.resumeMs)
                val duration = featured.record.durationMs?.let(::elapsedPlaybackTime)
                setTextViewText(R.id.widget_time, if (duration == null) position else "$position / $duration")
                progress(R.id.widget_progress, featured.record)
                setContentDescription(R.id.widget_play, context.getString(R.string.widget_resume_title, featured.title))
                setOnClickPendingIntent(R.id.widget_play, keys[featured.file.id]?.let { pending(context, id, it) })
            }
            if (expanded) secondary.forEachIndexed { index, row ->
                val card = more.getOrNull(index)
                setViewVisibility(row.root, if (card == null) View.GONE else View.VISIBLE)
                setImageViewBitmap(row.artwork, card?.artwork)
                setViewVisibility(row.artwork, if (card?.artwork == null) View.GONE else View.VISIBLE)
                setTextViewText(row.title, card?.title)
                setContentDescription(row.root, card?.let { context.getString(R.string.widget_resume_title, it.title) })
                setOnClickPendingIntent(row.root, card?.let { keys[it.file.id] }?.let { pending(context, id, it) })
                if (card != null) progress(row.progress, card.record)
            }
        }
    }

    private fun RemoteViews.progress(id: Int, record: WatchRecord) {
        val length = record.durationMs?.takeIf { it > 0 }
        setViewVisibility(id, if (length == null) View.INVISIBLE else View.VISIBLE)
        setProgressBar(id, 1000, if (length != null) libraryProgressValue(record.resumeMs, length) else 0, false)
    }

    private fun pending(context: Context, id: Int, key: String?): PendingIntent =
        PendingIntent.getActivity(context, 0, intent(context, id, key), PendingIntent.FLAG_IMMUTABLE)

    fun intent(context: Context, id: Int, key: String?): Intent =
        Intent(context, MainActivity::class.java).setAction(ACTION)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setData(Uri.Builder().scheme("pikpak-widget").authority(context.packageName).appendPath(id.toString())
                .appendPath(key ?: "open").build())

    private fun parts(context: Context, intent: Intent): Pair<Int, String>? {
        val route = intent.data ?: return null
        if (intent.action != ACTION || route.scheme != "pikpak-widget" || route.authority != context.packageName ||
            route.pathSegments.size != 2 || route.query != null || route.fragment != null) return null
        return (route.pathSegments[0].toIntOrNull()?.takeIf { it > 0 } ?: return null) to route.pathSegments[1]
    }

    fun resolve(context: Context, intent: Intent, access: PlaybackAccess, locked: Boolean): String? {
        if (locked) return null
        val (id, key) = parts(context, intent) ?: return null
        val profile = access.stamp?.account?.takeIf { it.dataScope == access.owner } ?: return null
        return key.takeIf { it.length == 36 }?.let { WidgetRoutes(context).verify(id, it, profile) }
    }
}
