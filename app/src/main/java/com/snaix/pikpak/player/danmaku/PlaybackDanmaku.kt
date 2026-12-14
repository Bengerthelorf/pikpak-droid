package com.snaix.pikpak.player.danmaku

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.PlaybackActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.drive.preview.message
import com.snaix.pikpak.library.MediaLibraryStore
import com.snaix.pikpak.player.PlaybackWork
import com.snaix.pikpak.player.playbackWork
import com.snaix.pikpak.player.readPlaybackCatalog
import com.snaix.pikpak.transfer.TransferHistory
import com.snaix.pikpak.ui.addFullWidth
import com.snaix.pikpak.ui.column
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.workspace.ScreenKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PlaybackDanmaku(
    private val activity: PlaybackActivity,
    private val overlay: DanmakuOverlay,
    private var title: String,
    fileId: String,
    private val owner: String?,
    private val dataContext: Context = activity,
    private val playbackWork: () -> PlaybackWork? = { activity.episodeWork },
    private val ownsPlayback: () -> Boolean = activity::ownsPlaybackData,
    private val offline: Boolean = false,
    private val chooseDocument: () -> Unit,
) {
    private val services = dataContext.getSharedPreferences("danmaku_service", Context.MODE_PRIVATE)
    private val cache = DanmakuCache(dataContext.cacheDir, owner)
    private val official by lazy { DanDanPlay.official(dataContext, cache) }
    private var provider = services.getString("address", null)?.let { runCatching { DanDanPlay.compatible(it, cache) }.getOrNull() } ?: official
    private val account = TransferHistory(dataContext)
    private val bindings = dataContext.getSharedPreferences("danmaku_matches", Context.MODE_PRIVATE)
    private val offlineDocuments = owner?.takeIf { offline }?.let {
        dataContext.getSharedPreferences("offline-danmaku-${digestKey(it)}", Context.MODE_PRIVATE)
    }
    private var mediaId = fileId
    private val seasons = owner?.let { DanmakuSeasonMemory(dataContext, it) }
    private var offForEpisode = false
    private fun owns() = ownsPlayback() && (owner == null || owner == account.verifiedAccountScope())
    private fun work() = playbackWork()?.takeIf { (it.season != null || it.kind != ScreenKind.Episode) && owns() }
    private fun season() = work()?.let { seasons?.get(provider.serviceId, it) }
    private fun refreshOffset() {
        overlay.offset = if (owns()) seasons?.offset(provider.serviceId, mediaId) ?: 0 else 0
    }
    private val bindingKey get() = if (owner != null && mediaId.isNotEmpty()) "$owner:$mediaId" else null
    private fun currentBindingKey() = bindingKey?.takeIf { owner == account.verifiedAccountScope() }?.let {
        // Keep existing official matches readable. Each compatible service owns its own episode IDs.
        if (provider.serviceId == DanDanPlay.OFFICIAL) it else digestKey("danmaku-match", it, provider.serviceId)
    }
    private var sourceUri: Uri? = null
    private var episodeId = 0L
    private var matchStatus: Int? = null
    private var job: Job? = null

    var generation = 0L
        private set

    fun changeMedia(title: String, fileId: String) {
        generation++
        matchStatus = null
        job?.cancel()
        sourceUri = null
        episodeId = 0
        this.title = title
        mediaId = fileId
        overlay.display(emptyList())
        offForEpisode = false
        refreshOffset()
        loadForPlayback()
    }

    fun menu() {
        val media = generation
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        if (provider.configured && !offline) {
            val work = work()
            val season = season()
            if (work != null) actions.add(R.string.danmaku_season to ::bindSeason)
            if (work != null && season != null) {
                actions.add(R.string.danmaku_season_remove to {
                    seasons?.set(provider.serviceId, work, null)
                    offForEpisode = true
                    job?.cancel()
                    episodeId = 0
                    overlay.display(emptyList())
                })
                if ((currentBindingKey()?.let { bindings.getLong(it, 0L) } ?: 0L) > 0L) {
                    actions.add(R.string.danmaku_season_use to {
                        currentBindingKey()?.let { bindings.edit().remove(it).apply() }
                        offForEpisode = false
                        loadForPlayback(manual = true)
                    })
                }
            }
            currentBindingKey()?.let { bindings.getLong(it, 0L) }?.takeIf { it > 0 }?.let { id ->
                actions.add(R.string.danmaku_matched to { loadEpisode(id) })
            }
            actions.add((if (provider === official) R.string.danmaku_search else R.string.danmaku_search_custom) to ::search)
        }
        if (!offline) actions.add(R.string.danmaku_service to ::configureService)
        actions.add(R.string.danmaku_import to chooseDocument)
        actions.add(R.string.danmaku_appearance to { showDanmakuAppearance(activity) })
        actions.add(R.string.danmaku_offset to ::editOffset)
        if (overlay.loaded || job?.isActive == true) actions.add(R.string.danmaku_off to {
            job?.cancel()
            offForEpisode = true
            sourceUri = null
            episodeId = 0
            offlineDocuments?.edit()?.remove(digestKey(mediaId))?.apply()
            overlay.display(emptyList())
        })
        val status = matchStatus?.takeIf { !overlay.loaded && !offForEpisode }
        AlertDialog.Builder(activity).setTitle(if (status == null) activity.getString(R.string.danmaku_title)
            else activity.getString(R.string.danmaku_title) + " · " + activity.getString(status))
            .setItems(actions.map { activity.getString(it.first) }.toTypedArray()) { _, which ->
                if (media == generation && owns()) actions[which].second()
            }
            .setNegativeButton(R.string.ui_cancel, null).show()
    }

    fun openXml(uri: Uri, remember: Boolean = true) = request({
        activity.contentResolver.openInputStream(uri)?.use(::readDanmakuXml).orEmpty()
    }) { comments ->
        if (show(comments)) {
            offForEpisode = false
            sourceUri = uri
            episodeId = 0
            if (remember && offlineDocuments != null && mediaId.isNotBlank() && uri.scheme == "content" && runCatching {
                    activity.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.isSuccess) {
                offlineDocuments.edit().putString(digestKey(mediaId), uri.toString()).apply()
            }
        }
    }

    fun save(to: Bundle) {
        to.putBoolean("danmakuEpisodeOff", offForEpisode)
        to.putLong("danmakuEpisode", episodeId)
        if (episodeId > 0) to.putString("danmakuService", provider.serviceId)
        sourceUri?.let { to.putString("danmakuDocument", it.toString()) }
    }

    fun restore(from: Bundle?, loadedComments: List<DanmakuComment> = emptyList()) {
        refreshOffset()
        offForEpisode = from?.getBoolean("danmakuEpisodeOff") == true
        if (offForEpisode) return
        if (offline) {
            val document = offlineDocuments?.getString(digestKey(mediaId), null)?.let(Uri::parse)
            if (document?.scheme == "content" &&
                activity.contentResolver.persistedUriPermissions.any { it.uri == document && it.isReadPermission }) {
                openXml(document, remember = false)
            } else {
                loadForPlayback()
            }
            return
        }
        val uri = from?.getString("danmakuDocument")?.let(Uri::parse)
        val id = from?.getLong("danmakuEpisode") ?: 0L
        val savedService = from?.getString("danmakuService") ?: DanDanPlay.OFFICIAL
        if (loadedComments.isNotEmpty() && (owner == null || owner == account.verifiedAccountScope()) &&
            (id == 0L || savedService == provider.serviceId)) {
            sourceUri = uri
            episodeId = id
            overlay.display(loadedComments)
            return
        }
        if (uri?.scheme == "content") openXml(uri)
        else if (id > 0 && provider.configured && savedService == provider.serviceId &&
            owns()) loadForPlayback(restoredId = id)
        else loadForPlayback()
    }

    private fun configureService() {
        val media = generation
        val address = AppCompatEditText(activity).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            hint = "https://…"
            setText(services.getString("address", ""))
        }
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.danmaku_service)
            .setMessage(R.string.danmaku_service_help).setView(address)
            .setPositiveButton(R.string.ui_done, null).setNegativeButton(R.string.ui_cancel, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (media != generation) { dialog.dismiss(); return@setOnClickListener }
                val input = address.text.toString().trim()
                val chosen = if (input.isEmpty()) official else runCatching { DanDanPlay.compatible(input, cache) }.getOrNull()
                if (chosen == null) {
                    address.error = activity.getString(R.string.danmaku_invalid_service)
                    return@setOnClickListener
                }
                if (chosen.serviceId != provider.serviceId) {
                    job?.cancel()
                    if (episodeId > 0) overlay.display(emptyList())
                    episodeId = 0
                    provider = chosen
                    offForEpisode = false
                    refreshOffset()
                    loadForPlayback()
                }
                services.edit().putString("address", input.takeIf(String::isNotEmpty)).apply()
                dialog.dismiss()
                menu()
            }
        }
        dialog.show()
    }

    private fun search() {
        val media = generation
        val service = provider
        val suggested = danmakuSearchQuery(title)
        val field = AppCompatEditText(activity).apply {
            setSingleLine()
            hint = activity.getString(R.string.danmaku_work_title)
            setText(suggested.title)
            selectAll()
        }
        val episode = AppCompatEditText(activity).apply {
            setSingleLine()
            hint = activity.getString(R.string.danmaku_episode_number)
            setText(suggested.episode)
        }
        val form = activity.column().apply {
            setPaddingRelative(activity.dp(24), 0, activity.dp(24), 0)
            addFullWidth(field)
            addFullWidth(episode)
        }
        val source = if (service === official) activity.getString(R.string.danmaku_official) else service.host
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.danmaku_search_on, source)).setView(form)
            .setPositiveButton(R.string.danmaku_find) { _, _ ->
                if (media != generation) return@setPositiveButton
                val query = field.text.toString().trim()
                if (query.length < 2) {
                    message(R.string.danmaku_refine)
                    return@setPositiveButton
                }
                val number = episode.text.toString().trim()
                request({ service.search(query, number) }) { matches ->
                    if (matches.episodes.isEmpty()) message(R.string.danmaku_no_match)
                    else {
                        if (matches.hasMore) message(R.string.danmaku_refine)
                        AlertDialog.Builder(activity).setTitle(R.string.danmaku_choose)
                            .setItems(matches.episodes.map { it.label }.toTypedArray()) { _, index ->
                                if (media == generation && service === provider) loadEpisode(matches.episodes[index].id, service)
                            }.setNegativeButton(R.string.ui_cancel, null).show()
                    }
                }
            }.setNegativeButton(R.string.ui_cancel, null).show()
    }

    private fun loadForPlayback(restoredId: Long? = null, manual: Boolean = false) {
        if (offForEpisode || !provider.configured) return
        val correction = currentBindingKey()?.let { bindings.getLong(it, 0L) }?.takeIf { it > 0 }
        val slot = work()?.binding?.part?.let(::danmakuSlot)
        val bound = slot?.let { season()?.episodes?.get(it) }
        val chosen = restoredId ?: correction ?: bound
        if (chosen != null && (offline || manual) && owns()) {
            loadEpisode(chosen, remember = false)
            return
        }
        val accountId = owner ?: return
        val file = mediaId.takeIf(String::isNotBlank) ?: return
        val service = provider
        val automatic = dataContext.danmakuPreferences().getBoolean(AUTO_DANMAKU, true)
        if (offline || !owns() || (!automatic && chosen == null)) return
        matchStatus = R.string.matching_comments
        request(quiet = true, read = {
            val saved = MediaLibraryStore(dataContext).read(accountId)
            val inLibrary = saved.sources.any { source -> source.files.orEmpty().any { it.id == file } }
            val library = if (inLibrary) dataContext.readPlaybackCatalog(accountId, saved, setOf(file)).library else null
            val target = library?.danmakuTarget(file)
            // Keep explicit season bindings outside the library. Never search using a raw drive filename.
            val id = when {
                restoredId != null -> restoredId
                bound != null -> correction ?: bound
                !automatic || target == null -> return@request null
                else -> correction ?: service.autoEpisode(target) ?: return@request null
            }
            currentCoroutineContext().ensureActive()
            id to service.comments(id, cacheOnly = inLibrary && target == null)
        }) { result ->
            matchStatus = if (result == null) R.string.danmaku_no_match else if (result.second.isEmpty()) R.string.danmaku_empty else null
            if (result != null && result.second.isNotEmpty()) {
                episodeId = result.first
                sourceUri = null
                overlay.display(result.second)
            }
        }
    }

    private fun bindSeason() {
        val work = work() ?: return
        val media = generation
        val service = provider
        val field = AppCompatEditText(activity).apply {
            setSingleLine()
            setText(work.binding.title)
            selectAll()
        }
        AlertDialog.Builder(activity).setTitle(R.string.danmaku_season)
            .setMessage(activity.getString(R.string.danmaku_season_consent, service.host))
            .setView(field).setPositiveButton(R.string.danmaku_find) { _, _ ->
                if (media != generation || service !== provider || !owns()) return@setPositiveButton
                val query = field.text.toString().trim()
                val number = work.season ?: 0
                if (query.length < 2) { message(R.string.danmaku_refine); return@setPositiveButton }
                request({ danmakuSeasons(service.search(query), number) }) { candidates ->
                    if (candidates.isEmpty()) { message(R.string.danmaku_no_match); return@request }
                    AlertDialog.Builder(activity).setTitle(R.string.danmaku_choose)
                        .setItems(candidates.map { "${it.title} · ${it.episodes.size}" }.toTypedArray()) { _, index ->
                            if (media == generation && service === provider && owns()) {
                                seasons?.set(service.serviceId, work, candidates[index])
                                offForEpisode = false
                                loadForPlayback(manual = true)
                            }
                        }.setNegativeButton(R.string.ui_cancel, null).show()
                }
            }.setNegativeButton(R.string.ui_cancel, null).show()
    }

    private fun editOffset() {
        val media = generation
        val service = provider
        if (mediaId.isNotEmpty()) refreshOffset()
        val entry = AppCompatEditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine()
            setText(this@PlaybackDanmaku.overlay.offset.toString())
            selectAll()
        }
        AlertDialog.Builder(activity).setTitle(R.string.danmaku_offset).setView(entry)
            .setPositiveButton(R.string.ui_save) { _, _ ->
                if (media != generation || service !== provider || !owns()) return@setPositiveButton
                val offset = entry.text.toString().toIntOrNull()?.takeIf { it in -60_000..60_000 } ?: return@setPositiveButton
                if (mediaId.isNotEmpty()) seasons?.setOffset(service.serviceId, mediaId, offset)
                overlay.offset = offset
            }.setNegativeButton(R.string.ui_cancel, null).show()
    }

    private fun loadEpisode(id: Long, service: DanDanPlay = provider, remember: Boolean = true) =
        request({ service.comments(id, cacheOnly = offline) }) { comments ->
        if (offline && comments.isEmpty()) return@request
        if (show(comments)) {
            offForEpisode = false
            episodeId = id
            sourceUri = null
            if (remember) currentBindingKey()?.let { bindings.edit().putLong(it, id).apply() }
        }
    }

    private fun show(comments: List<DanmakuComment>): Boolean {
        if (comments.isEmpty()) message(R.string.danmaku_empty) else overlay.display(comments)
        return comments.isNotEmpty()
    }

    private fun <T> request(read: suspend () -> T, quiet: Boolean = false, accept: (T) -> Unit) {
        job?.cancel()
        val media = generation
        val service = provider
        fun current() = media == generation && service === provider && owns()
        job = activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { read() }
                if (current()) accept(result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: DanmakuServiceError) {
                if (quiet && current()) matchStatus = R.string.danmaku_failed
                if (quiet || !current()) return@launch
                message(when (error.status) {
                    401, 403 -> R.string.danmaku_denied
                    429 -> R.string.danmaku_limit
                    else -> R.string.danmaku_failed
                })
            } catch (_: Exception) {
                if (quiet && current()) matchStatus = R.string.danmaku_failed
                if (!quiet && current()) message(R.string.danmaku_failed)
            }
        }
    }

    private fun message(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_SHORT).show()
}
