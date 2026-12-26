package com.snaix.pikpak.drive.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AtomicFile
import android.util.Base64
import android.util.LruCache
import com.snaix.pikpak.R
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.account.AccountSessions
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.settings.APPEARANCE_PREVIEW_CACHE
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.icon
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class PreviewDiskCache private constructor(
    context: Context, private val fillOnly: Boolean, private val accountScope: () -> String?,
) {
    constructor(context: Context, accountScope: () -> String?) : this(context, false, accountScope)
    private val directory = File(context.cacheDir, "drive-previews")
    private val preferences = context.appearancePreferences()
    private val budget = PreviewCacheBudget.forDirectory(directory)

    val generation: Long get() = budget.generation
    private val initialGeneration = generation

    fun usage(): PreviewCacheUsage = synchronized(budget) {
        budget.refresh()
        budget.usage()
    }

    fun applyLimits(): PreviewCacheUsage = synchronized(budget) {
        budget.refresh(force = true)
        val limits = PreviewCacheLimits.read(preferences)
        budget.trim(limits)
        if (budget.exceedsLimits(limits)) throw java.io.IOException(appString(R.string.model_preview_trim_failed))
        budget.usage()
    }

    fun clear(): PreviewCacheUsage = synchronized(budget) { budget.clear() }

    fun account(): String? = if (preferences.getBoolean(APPEARANCE_PREVIEW_CACHE, false)) accountScope() else null

    @Volatile var reachedCapacity = false
        private set

    fun contains(key: String, owner: String): Boolean = synchronized(budget) {
        val file = cacheFile(key, owner) ?: return@synchronized false
        file.isFile
    }

    fun warmupSlots(): Int = synchronized(budget) {
        // Account for Android reclaiming cache files while the app was idle.
        budget.refresh(force = true)
        budget.remaining(PreviewCacheLimits.read(preferences))
    }

    fun read(key: String, account: String): Bitmap? = synchronized(budget) {
        val file = cacheFile(key, account) ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        BitmapFactory.decodeFile(file.path)
    }

    fun write(key: String, bitmap: Bitmap, account: String, requestGeneration: Long = generation) = synchronized(budget) {
        if (requestGeneration != generation || (fillOnly && initialGeneration != generation)) return@synchronized
        val file = cacheFile(key, account) ?: return@synchronized
        runCatching {
            directory.mkdirs()
            budget.refresh()
            val limits = PreviewCacheLimits.read(preferences)
            if (fillOnly) {
                if (budget.contains(file) && file.exists()) return@synchronized
                if (budget.remaining(limits) == 0) {
                    // Reconcile space Android may have reclaimed while this batch was running.
                    budget.refresh(force = true)
                    if (budget.remaining(limits) == 0) {
                        reachedCapacity = true
                        return@synchronized
                    }
                }
            }
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw error
            }
            val imageBytes = budget.written(file)
            if (limits.sizeEnabled && imageBytes > limits.maxBytes) {
                budget.remove(file)
            } else if (fillOnly && budget.exceedsLimits(limits)) {
                // A manual fill must not displace a preview the user already viewed.
                budget.remove(file)
                reachedCapacity = true
            } else if (!fillOnly) {
                // Multiple writes can have the same filesystem timestamp. Keep the just-viewed image.
                budget.trim(limits, keep = file)
            }
        }
        Unit
    }

    fun invalidate(key: String) = synchronized(budget) {
        val owner = account() ?: return@synchronized
        val file = cacheFile(key, owner) ?: return@synchronized
        budget.refresh()
        budget.remove(file)
    }

    private fun cacheFile(key: String, scope: String): File? {
        if (!preferences.getBoolean(APPEARANCE_PREVIEW_CACHE, false)) return null
        if (accountScope() != scope) return null
        return File(directory, "${digestKey(scope, key)}.png")
    }

    companion object {
        fun forWarmup(context: Context, accountScope: () -> String?) = PreviewDiskCache(context, true, accountScope)
    }
}

internal class FolderCovers(
    private val context: Context,
    private val previews: CloudPreviews,
    private val disk: PreviewDiskCache,
    private val accountScope: () -> String?,
    private val captureAccount: (() -> AccountSession?)? = null,
    private val cachedChildren: (suspend (String) -> List<CloudFile>?)? = null,
    private val visitedChildren: (suspend (String) -> List<CloudFile>?)? = null,
    private val listChildren: suspend (String) -> List<CloudFile>,
) {
    private val selections = FolderCoverSelections(context)
    private val memory = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val coverSlots = Semaphore(2)
    private val diskMutations = Mutex()
    private var cacheRevision = 0L
    private val forceReads = mutableSetOf<String>()
    private var memoryGeneration = disk.generation

    fun selection(folder: CloudFile): List<FolderCoverItem> =
        accountScope()?.let { selections.selection(it, folder.id) }.orEmpty()

    fun setSelection(folder: CloudFile, selected: List<FolderCoverItem>) {
        accountScope()?.let { selections.set(it, folder.id, selected) }
    }

    fun clearMemory() = synchronized(memory) {
        memoryGeneration = disk.generation
        cacheRevision++
        memory.evictAll()
        forceReads.clear()
    }

    private fun cachedCover(key: String): Bitmap? = synchronized(memory) {
        if (memoryGeneration != disk.generation) clearMemory()
        memory.get(key)
    }

    // Lightweight binding identity. The bitmap key is resolved off the main thread from
    // the current contents, not the parent timestamp (which can survive deletion of every file).
    fun key(folder: CloudFile, selection: List<FolderCoverItem>): String =
        digestKey("folder-cover-v4", accountScope().orEmpty(), folder.id, encodeSelection(selection).toString())

    private fun encodeSelection(selection: List<FolderCoverItem>): JSONArray = JSONArray(selection.map { item ->
        item.parentId?.let { parent ->
            JSONObject().put("id", item.id).put("parent", parent)
        } ?: item.id
    })

    fun invalidate(keys: List<String>) = synchronized(memory) {
        cacheRevision++
        forceReads.clear()
        forceReads.addAll(keys)
    }

    suspend fun candidates(parentId: String): List<CloudFile> =
        eligible(parentId, listChildren(parentId)).sortedWith(coverOrder)

    private fun eligible(parent: String, files: List<CloudFile>) = files.filter {
        it.id.isNotBlank() && it.id != parent && (it.folder || it.thumbnail != null || it.isCoverMedia())
    }

    private data class Choice(val file: CloudFile, val folder: String? = null)
    private data class Plan(val key: String, val choices: List<Choice>, val complete: Boolean)

    /** Bound both directory discovery and image requests. Do not fetch videos just to draw icons.
     * A failure to resolve a child is not evidence of an empty folder. */
    private suspend fun plan(request: FolderCoverRequest, fresh: Boolean): Plan {
        val listings = mutableMapOf<String, List<CloudFile>>()
        var complete = true
        suspend fun entries(parent: String): List<CloudFile> = listings.getOrPut(parent) {
            val files = try {
                when {
                    fresh -> listChildren(parent)
                    else -> visitedChildren?.invoke(parent)
                        ?: if (parent == request.folder.id &&
                            (request.folder.folderStats as? com.snaix.pikpak.cloud.FolderStats.Complete)?.isEmpty == true)
                            emptyList() else cachedChildren?.invoke(parent) ?: listChildren(parent)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (parent == request.folder.id || error is CloudError && error.code in
                    setOf("auth", "owner_changed", "cancelled")) throw error
                complete = false
                emptyList()
            }
            eligible(parent, files).sortedWith(coverOrder)
        }
        val root = request.folder.id
        val direct = entries(root)
        val choices = mutableListOf<Choice>()
        val visited = mutableSetOf(root)
        suspend fun addChild(child: CloudFile) {
            var folder = child
            for (level in 0 until CHILD_LOOKUPS) {
                if (!visited.add(folder.id)) return
                val files = entries(folder.id)
                val media = files.filter { it.isCoverMedia() }.take(CHILD_MEDIA_ATTEMPTS)
                if (media.isNotEmpty()) {
                    choices += media.map { Choice(it, child.id) }
                    return
                }
                folder = files.firstOrNull { it.folder && it.id !in visited } ?: return
            }
        }
        for (selection in request.selection) {
            val parent = selection.parentId ?: root
            // Do not resolve a previously selected descendant of a now empty root.
            if (parent != root && direct.none { it.folder }) continue
            if (selection.parentPath?.firstOrNull()?.let { first -> direct.none { it.folder && it.id == first } } == true) continue
            val item = entries(parent).firstOrNull { it.id == selection.id } ?: continue
            if (item.folder) addChild(item) else choices += Choice(item)
        }
        if (choices.isEmpty()) {
            val media = direct.filter { it.isCoverMedia() }.take(MAX_ATTEMPTS)
            choices += media.map { Choice(it) }
            if (media.size < LIMIT) {
                for (folder in direct.asSequence().filter(CloudFile::folder).take(LIMIT)) {
                    addChild(folder)
                    if (choices.map { it.folder ?: it.file.id }.distinct().size >= LIMIT) break
                }
            }
            // A PDF thumbnail or album art is a last resort, never ahead of a video or photo.
            choices += direct.asSequence().filter { !it.folder && !it.isCoverMedia() }
                .take(LIMIT).map { Choice(it) }
        }
        val bounded = choices.distinctBy { it.file.id }.take(MAX_ATTEMPTS)
        val identity = JSONArray()
        for ((file, folder) in bounded) identity.put(JSONArray().put(folder.orEmpty())
            .put(file.previewDiskKey("cover")).put(file.category.name).put(file.thumbnail != null))
        return Plan(digestKey(request.key, identity.toString()), bounded, complete)
    }

    /** Prewarming and visible tiles must agree on the content-based disk key. */
    suspend fun storageKey(request: FolderCoverRequest): String? {
        val plan = plan(request, fresh = false)
        return plan.key.takeIf { plan.choices.isNotEmpty() }
    }

    suspend fun load(request: FolderCoverRequest): Bitmap? {
        if (request.key != key(request.folder, request.selection)) return null
        val stamp = captureAccount?.let { AccountSessions.captureRequestSession(it) }
        if (captureAccount != null && stamp == null) return null
        val owner = disk.account()
        val generation = disk.generation
        val revision = synchronized(memory) {
            if (memoryGeneration != generation) clearMemory()
            cacheRevision
        }
        fun current() = captureAccount?.invoke() == stamp && generation == disk.generation &&
            synchronized(memory) { revision == cacheRevision } && request.key == key(request.folder, request.selection)
        return coverSlots.withPermit {
            if (!current()) return@withPermit null
            try {
                withContext(Dispatchers.IO + AccountSessions.bind(stamp)) {
                    val fresh = synchronized(memory) { request.key in forceReads }
                    val plan = plan(request, fresh)
                    if (!current()) return@withContext null
                    if (fresh) synchronized(memory) { if (revision == cacheRevision) forceReads.remove(request.key) }
                    if (plan.choices.isEmpty()) return@withContext null
                    if (!fresh) {
                        cachedCover(plan.key)?.let { return@withContext it }
                        val saved = owner?.let { diskMutations.withLock { disk.read(plan.key, owner) } }
                        if (saved != null) {
                            synchronized(memory) { if (current()) memory.put(plan.key, saved) }
                            return@withContext saved
                        }
                    }
                    val layers = mutableListOf<CoverLayer>()
                    val represented = mutableSetOf<String>()
                    var complete = plan.complete
                    for ((file, folder) in plan.choices) {
                        if (folder != null && folder in represented) continue
                        if (!current()) return@withContext null
                        val image = previews.thumbnail(PreviewFile(file, canRefreshLink = true, fetchMissing = true),
                            generation, fetchMissing = true)
                        if (image == null) {
                            complete = false
                            continue
                        }
                        if (folder != null) represented += folder
                        layers += CoverLayer(image, folder != null)
                        if (layers.size == LIMIT) break
                    }
                    if (layers.isEmpty() || !current()) return@withContext null
                    val cover = coverBitmap(context, layers)
                    // Revisit transient misses. Never persist partial results as permanent covers.
                    if (complete) diskMutations.withLock {
                        if (current()) {
                            synchronized(memory) { if (revision == cacheRevision) memory.put(plan.key, cover) }
                            if (owner != null) disk.write(plan.key, cover, owner, generation)
                        }
                    }
                    cover
                }?.takeIf { current() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        const val LIMIT = 3
        private const val CHILD_LOOKUPS = 2
        private const val CHILD_MEDIA_ATTEMPTS = 2
        private const val MAX_ATTEMPTS = 6
        private val coverOrder = compareBy<CloudFile> { it.thumbnail == null && !it.folder }
            .thenByDescending { it.modifiedAt }.thenBy(CloudFile::name).thenBy(CloudFile::id)
    }
}

internal fun CloudFile.isCoverMedia() = category == FileCategory.Video || category == FileCategory.Image

internal data class FolderCoverRequest(val folder: CloudFile, val selection: List<FolderCoverItem>, val key: String)

private data class CoverLayer(val image: Bitmap, val folder: Boolean)

internal fun digestKey(vararg parts: String): String = Base64.encodeToString(
    MessageDigest.getInstance("SHA-256").digest(JSONArray(parts.toList()).toString().toByteArray()),
    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
)

private fun coverBitmap(context: Context, layers: List<CoverLayer>): Bitmap {
    require(layers.isNotEmpty())
    val bitmap = Bitmap.createBitmap(192, 124, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val path = Path()
    val folderIcon = if (layers.any(CoverLayer::folder)) context.icon(Symbol.Folder, 0xff456179.toInt()) else null
    for (index in layers.indices.reversed()) {
        val layer = layers[index]
        val image = layer.image
        val offset = when (index) { 1 -> -38f; 2 -> 38f; else -> 0f }
        val y = if (index == 0) 20f else 11f
        val card = RectF(48f + offset, y, 144f + offset, y + 92f)
        canvas.save()
        canvas.rotate(if (index == 0) 0f else offset / 3f, card.centerX(), card.centerY())
        paint.color = 0x50000000
        canvas.drawRoundRect(RectF(card).apply { offset(0f, 3f) }, 9f, 9f, paint)
        paint.color = Color.WHITE
        canvas.drawRoundRect(card, 9f, 9f, paint)
        val inner = RectF(card).apply { inset(3f, 3f) }
        path.reset()
        path.addRoundRect(inner, 6f, 6f, Path.Direction.CW)
        canvas.clipPath(path)
        val side = minOf(image.width, image.height)
        val left = (image.width - side) / 2
        val top = (image.height - side) / 2
        canvas.drawBitmap(image, Rect(left, top, left + side, top + side), inner, paint)
        if (layer.folder && folderIcon != null) {
            val x = inner.right.toInt() - 6
            val bottom = inner.bottom.toInt() - 6
            paint.color = Color.WHITE
            canvas.drawRoundRect(RectF(x - 24f, bottom - 24f, x + 2f, bottom + 2f), 5f, 5f, paint)
            folderIcon.bounds = Rect(x - 22, bottom - 22, x, bottom)
            folderIcon.draw(canvas)
        }
        canvas.restore()
    }
    return bitmap
}
