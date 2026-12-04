package com.snaix.pikpak

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PlaybackDanmaku(
    private val activity: PlaybackActivity,
    private val overlay: DanmakuOverlay,
    private val title: String,
    fileId: String,
    private val owner: String?,
    private val chooseDocument: () -> Unit,
) {
    private val services = activity.getSharedPreferences("danmaku_service", Context.MODE_PRIVATE)
    private val cache = DanmakuCache(activity.cacheDir, owner)
    private val official by lazy { DanDanPlay.official(activity, cache) }
    private var provider = services.getString("address", null)?.let { runCatching { DanDanPlay.compatible(it, cache) }.getOrNull() } ?: official
    private val account = TransferHistory(activity)
    private val bindings = activity.getSharedPreferences("danmaku_matches", Context.MODE_PRIVATE)
    private val bindingKey = if (owner != null && fileId.isNotEmpty()) "$owner:$fileId" else null
    private fun currentBindingKey() = bindingKey?.takeIf { owner == account.verifiedAccountScope() }?.let {
        // Keep existing official matches readable. Each compatible service owns its own episode IDs.
        if (provider.serviceId == DanDanPlay.OFFICIAL) it else digestKey("danmaku-match", it, provider.serviceId)
    }
    private var sourceUri: Uri? = null
    private var episodeId = 0L
    private var job: Job? = null

    fun menu() {
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        if (provider.configured) {
            currentBindingKey()?.let { bindings.getLong(it, 0L) }?.takeIf { it > 0 }?.let { id ->
                actions.add(R.string.danmaku_matched to { loadEpisode(id) })
            }
            actions.add((if (provider === official) R.string.danmaku_search else R.string.danmaku_search_custom) to ::search)
        }
        actions.add(R.string.danmaku_service to ::configureService)
        actions.add(R.string.danmaku_import to chooseDocument)
        actions.add(R.string.danmaku_appearance to { showDanmakuAppearance(activity) })
        if (overlay.loaded || job?.isActive == true) actions.add(R.string.danmaku_off to {
            job?.cancel()
            sourceUri = null
            episodeId = 0
            overlay.display(emptyList())
        })
        AlertDialog.Builder(activity).setTitle(R.string.danmaku_title)
            .setItems(actions.map { activity.getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton(R.string.ui_cancel, null).show()
    }

    fun openXml(uri: Uri) = request({
        activity.contentResolver.openInputStream(uri)?.use(::readDanmakuXml).orEmpty()
    }) { comments ->
        if (show(comments)) {
            sourceUri = uri
            episodeId = 0
        }
    }

    fun save(to: Bundle) {
        to.putLong("danmakuEpisode", episodeId)
        if (episodeId > 0) to.putString("danmakuService", provider.serviceId)
        sourceUri?.let { to.putString("danmakuDocument", it.toString()) }
    }

    fun restore(from: Bundle?, loadedComments: List<DanmakuComment> = emptyList()) {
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
            (owner == null || owner == account.verifiedAccountScope())) loadEpisode(id)
    }

    private fun configureService() {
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
                }
                services.edit().putString("address", input.takeIf(String::isNotEmpty)).apply()
                dialog.dismiss()
                menu()
            }
        }
        dialog.show()
    }

    private fun search() {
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
                                if (service === provider) loadEpisode(matches.episodes[index].id, service)
                            }.setNegativeButton(R.string.ui_cancel, null).show()
                    }
                }
            }.setNegativeButton(R.string.ui_cancel, null).show()
    }

    private fun loadEpisode(id: Long, service: DanDanPlay = provider) = request({ service.comments(id) }) { comments ->
        if (show(comments)) {
            episodeId = id
            sourceUri = null
            currentBindingKey()?.let { bindings.edit().putLong(it, id).apply() }
        }
    }

    private fun show(comments: List<DanmakuComment>): Boolean {
        if (comments.isEmpty()) message(R.string.danmaku_empty) else overlay.display(comments)
        return comments.isNotEmpty()
    }

    private fun <T> request(read: () -> T, accept: (T) -> Unit) {
        job?.cancel()
        job = activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { read() }
                if (!activity.isFinishing) accept(result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: DanmakuServiceError) {
                message(when (error.status) {
                    401, 403 -> R.string.danmaku_denied
                    429 -> R.string.danmaku_limit
                    else -> R.string.danmaku_failed
                })
            } catch (_: Exception) {
                message(R.string.danmaku_failed)
            }
        }
    }

    private fun message(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_SHORT).show()
}
