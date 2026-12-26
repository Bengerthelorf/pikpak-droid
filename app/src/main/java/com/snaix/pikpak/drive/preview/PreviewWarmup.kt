package com.snaix.pikpak.drive.preview

import android.content.Context
import android.util.LruCache
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.DriveDirectoryQueue
import com.snaix.pikpak.drive.DriveListingCache
import com.snaix.pikpak.drive.syncDriveIndex
import com.snaix.pikpak.settings.APPEARANCE_PREVIEW_CACHE
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.settings.appearancePreferences
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class CacheWarmupTarget(val title: Int, val description: Int) {
    Directory(R.string.ui_cache_directory_now, R.string.ui_cache_directory),
    Previews(R.string.ui_cache_previews_now, R.string.ui_cache_previews),
}

internal data class CacheWarmupState(
    val running: Boolean = false,
    val summary: String = "",
    val completed: Int = 0,
    val total: Int? = null,
    val target: CacheWarmupTarget? = null,
    val stage: CacheWarmupTarget = CacheWarmupTarget.Directory,
)

/** Fills the same account-scoped entries consumed by the file list and icon view. */
internal class PreviewWarmup(
    private val context: Context,
    private val api: Gateway,
    private val owner: String,
    private val currentOwner: () -> String?,
    private val disk: PreviewDiskCache = PreviewDiskCache.forWarmup(context, currentOwner),
    private val previews: CloudPreviews = CloudPreviews(disk = disk, allowOriginalImage = false) { api.call("links", "id" to it) as? JSONObject },
    private val previewsStillRequested: () -> Boolean = { true },
    private val listingOwner: () -> String? = currentOwner,
    private val onIndexSynced: () -> Unit = {},
) {
    private class PreviewStageStopped(val reason: Int) : CancellationException()
    private val previewGeneration = disk.generation

    private val scan = UUID.randomUUID().toString()
    @Volatile private var cancelled = false
    @Volatile private var scanning = false
    private val scanLock = Any()

    // Discovery and cover composition read the same listings, including the cover's child lookahead.
    private val listings = object : LruCache<String, List<CloudFile>>(4096) {
        override fun sizeOf(key: String, value: List<CloudFile>) = (value.size + 1).coerceAtMost(4096)
    }
    private val covers = FolderCovers(context, previews, disk, currentOwner, listChildren = ::children)
    private val prefs = context.appearancePreferences()
    private val listingCache = DriveListingCache(context)
    private var useIndex = false

    /** This is callable from a second IO thread while JNI is waiting on the server. */
    fun cancel() {
        cancelled = true
        synchronized(scanLock) {
            if (scanning) runCatching { api.call("folder_stats_cancel", "scan" to scan) }
        }
    }

    private suspend fun checkpoint() {
        currentCoroutineContext().ensureActive()
        if (cancelled || owner != currentOwner()) throw CancellationException(appString(R.string.model_cache_stopped))
    }

    private suspend fun previewCheckpoint() {
        checkpoint()
        if (!prefs.getBoolean(APPEARANCE_PREVIEW_CACHE, false)) {
            throw PreviewStageStopped(R.string.model_cache_previews_disabled)
        }
        if (disk.generation != previewGeneration || !previewsStillRequested()) {
            throw PreviewStageStopped(R.string.model_cache_previews_cleared)
        }
    }

    private suspend fun children(id: String): List<CloudFile> {
        previewCheckpoint()
        listings.get(id)?.let { return it }
        val files = if (useIndex) api.cachedDriveListing(id) else listingCache.read(owner, id)
        previewCheckpoint()
        return checkNotNull(files) { appString(R.string.model_cache_cannot_read) }
            .filter { it.id.isNotBlank() && (it.folder || it.thumbnail != null || it.isCoverMedia()) }
            .also { listings.put(id, it) }
    }

    suspend fun run(target: CacheWarmupTarget, progress: suspend (CacheWarmupState) -> Unit): String = withContext(Dispatchers.IO) {
        checkpoint()
        // The service binds the gateway to an already initialized account session.
        check(owner == listingOwner()) { appString(R.string.model_cache_identify_account) }
        try {
            cacheDirectory(progress)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            checkpoint()
            return@withContext incomplete(R.string.model_cache_directory_incomplete, error)
        }
        val ready = appString(R.string.model_cache_directory_ready)
        if (target == CacheWarmupTarget.Directory) return@withContext ready
        val result = try {
            fillPreviews(progress)
        } catch (stopped: PreviewStageStopped) {
            appString(stopped.reason)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            checkpoint()
            incomplete(R.string.model_cache_previews_incomplete, error)
        }
        listOf(ready, result).joinToString(appString(R.string.model_stage_separator))
    }

    private fun incomplete(label: Int, error: Exception): String {
        val reason = error.message?.trimEnd('。', '.')?.takeIf(String::isNotBlank)
        return if (reason == null) appString(label) else appString(R.string.model_cache_failure_reason, appString(label), reason)
    }

    private suspend fun cacheDirectory(progress: suspend (CacheWarmupState) -> Unit) {
        progress(CacheWarmupState(true, appString(R.string.model_cache_building_directory)))
        if (api.supportsCachedDriveListing) {
            try {
                syncIndex()
                check(api.cachedDriveListing("") != null) { appString(R.string.model_cache_root_unreadable) }
                checkpoint()
                useIndex = true
                onIndexSynced()
                return
            } catch (error: CloudError) {
                if (error.code != "index_unavailable") throw error
            }
        }

        // Compatibility path for cores without a local directory reader. Save every listing before
        // fetching an image, and let preview discovery reuse those same listings.
        val directories = DriveDirectoryQueue()
        var completed = 0
        while (true) {
            val parent = directories.takeNext() ?: break
            checkpoint()
            val ticket = listingCache.beginRead()
            val reason = if (parent.isEmpty()) R.string.model_cache_root_unreadable else R.string.model_cache_cannot_read
            val response = api.call("files", "parent" to parent) as? JSONArray ?: error(appString(reason))
            checkpoint()
            val files = response.files()
            val saved = if (listingCache.write(owner, parent, files, ticket)) files else listingCache.read(owner, parent)
            checkNotNull(saved) { appString(R.string.model_cache_save_directory_failed) }
            saved.forEach { if (it.folder && it.id.isNotBlank()) directories.enqueue(it.id) }
            progress(CacheWarmupState(true, appString(R.string.model_cache_directory_progress, ++completed), completed))
        }
        checkpoint()
        onIndexSynced()
    }

    private suspend fun syncIndex() {
        checkpoint()
        synchronized(scanLock) {
            if (cancelled) throw CancellationException()
            api.call("folder_stats_begin", "scan" to scan, "root" to false, "fresh" to false)
            scanning = true
        }
        try {
            checkpoint()
            // The native index coalesces concurrent syncs for the same account's SQLite path.
            api.syncDriveIndex(listingCache, listingOwner(), scan, reportUnavailable = true)
            checkpoint()
        } finally {
            synchronized(scanLock) {
                scanning = false
                runCatching { api.call("folder_stats_cancel", "scan" to scan) }
            }
        }
    }

    private suspend fun fillPreviews(progress: suspend (CacheWarmupState) -> Unit): String {
        previewCheckpoint()
        var slots = disk.warmupSlots()
        if (slots == 0) return appString(R.string.model_cache_limit_reached)
        val pending = ArrayDeque<CloudFile>()
        val seenFolders = mutableSetOf("")
        val planned = linkedMapOf<String, CloudFile>()
        var current: CloudFile? = null
        var scanned = 0
        var skipped = 0
        var capped = false
        var saved = 0
        var completed = 0

        suspend fun saveBatch(finalBatch: Boolean) {
            val total = if (finalBatch) completed + planned.size else null
            for ((key, file) in planned) {
                previewCheckpoint()
                if (disk.reachedCapacity) break
                val label = if (total == null) appString(R.string.model_cache_processed, completed) else "$completed/$total"
                progress(CacheWarmupState(true, appString(R.string.model_cache_previews_progress, label), completed, total,
                    stage = CacheWarmupTarget.Previews))
                if (!disk.contains(key, owner)) {
                    if (file.folder) {
                        val selection = covers.selection(file)
                        val request = FolderCoverRequest(file, selection, covers.key(file, selection))
                        if (key == covers.storageKey(request)) covers.load(request)
                    } else {
                        previews.thumbnail(PreviewFile(file, canRefreshLink = true), fetchMissing = file.isCoverMedia())
                    }
                }
                previewCheckpoint()
                completed++
                if (disk.contains(key, owner)) saved++ else if (!disk.reachedCapacity) skipped++
            }
            planned.clear()
        }

        suspend fun enqueue(key: String, file: CloudFile) {
            if (disk.contains(key, owner)) return
            planned[key] = file
            // Large user-selected limits need bounded discovery memory, including for one very large folder.
            if (planned.size >= 512 && planned.size < slots) {
                saveBatch(finalBatch = false)
                slots = disk.warmupSlots()
            }
        }
        fun planningLimitReached(): Boolean {
            if (disk.reachedCapacity) return true
            if (planned.size < slots) return false
            // The user can raise or turn off a limit while the service is discovering previews.
            slots = disk.warmupSlots()
            return planned.size >= slots
        }

        do {
            previewCheckpoint()
            progress(CacheWarmupState(true, appString(R.string.model_cache_scan_progress, scanned),
                stage = CacheWarmupTarget.Previews))
            val folder = current
            val entries = try {
                children(folder?.id.orEmpty())
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (folder == null) {
                    val reason = error.message?.takeIf { it.isNotBlank() }
                    throw IllegalStateException(if (reason == null) appString(R.string.model_cache_root_unreadable) else appString(R.string.model_cache_root_error, reason), error)
                }
                if (error is CloudError && error.code == "auth") throw error
                skipped++
                emptyList()
            }
            scanned++
            if (folder != null && entries.isNotEmpty()) {
                val selection = covers.selection(folder)
                val request = FolderCoverRequest(folder, selection, covers.key(folder, selection))
                covers.storageKey(request)?.let { enqueue(it, folder) }
            }
            for (file in entries) {
                if (planningLimitReached()) {
                    capped = true
                    break
                }
                if (file.folder) {
                    if (seenFolders.add(file.id)) pending.addLast(file)
                } else {
                    val key = file.previewDiskKey("thumbnail")
                    enqueue(key, file)
                }
            }
            if (!capped && pending.isNotEmpty() && planningLimitReached()) capped = true
            current = pending.removeFirstOrNull()
        } while (current != null && !capped)

        saveBatch(finalBatch = true)
        return buildList {
            add(if (completed == 0 && skipped == 0 && !disk.reachedCapacity) appString(R.string.model_cache_already_saved) else appString(R.string.model_cache_saved_count, saved))
            if (skipped > 0) add(appString(R.string.model_cache_skipped_count, skipped))
            if (capped || disk.reachedCapacity) add(appString(R.string.model_cache_limit_reached))
        }.joinToString(appString(R.string.model_item_separator))
    }
}
