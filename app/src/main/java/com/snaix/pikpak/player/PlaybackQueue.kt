package com.snaix.pikpak.player

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.R
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.transfer.writeAtomic
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class QueueVideo(val id: String, val title: String, val parent: String?) {
    fun json(): JSONObject = JSONObject().put("id", id).put("title", title).put("parent", parent)
    fun file(): CloudFile = CloudFile(id, title, folder = false, parentId = parent)

    companion object {
        fun from(file: CloudFile, parent: String? = file.parentId) = QueueVideo(file.id, file.name, parent)
        fun from(json: JSONObject) = QueueVideo(json.getString("id"), json.getString("title"),
            json.optString("parent").takeIf { !json.isNull("parent") })
    }
}

internal fun VideoQueue.dialog(context: android.content.Context, select: (QueueVideo) -> Unit) =
    androidx.appcompat.app.AlertDialog.Builder(context).setTitle(R.string.queue_title)
        .setSingleChoiceItems(videos.map(QueueVideo::title).toTypedArray(), currentIndex) { dialog, index ->
            dialog.dismiss()
            select(videos[index])
        }
        .setNegativeButton(R.string.ui_close, null)

internal data class VideoQueue(
    val videos: List<QueueVideo>,
    val current: String,
    val autoplay: Boolean = false,
    val position: Long = 0L,
    val duration: Long? = null,
    val ended: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val progressAt: Long? = null,
) {
    init { require(videos.any { it.id == current } && videos.map(QueueVideo::id).distinct().size == videos.size) }

    val currentIndex get() = videos.indexOfFirst { it.id == current }
    val currentVideo get() = videos[currentIndex]

    fun around(direction: Int): List<QueueVideo> = if (direction > 0) videos.drop(currentIndex + 1)
        else videos.take(currentIndex).asReversed()

    fun playing(video: QueueVideo, position: Long): VideoQueue = copy(
        videos = videos.map { if (it.id == video.id) video else it },
        current = video.id, position = position, duration = null, ended = false, progressAt = null,
    )

    fun moving(video: QueueVideo, direction: Int): VideoQueue {
        val from = videos.indexOfFirst { it.id == video.id }
        val to = from + direction
        if (from !in videos.indices || to !in videos.indices) return this
        return copy(videos = videos.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun without(video: QueueVideo): VideoQueue =
        if (video.id == current) this else copy(videos = videos.filterNot { it.id == video.id })
}

internal class PlaybackQueues(context: Context) {
    private val root = File(context.noBackupFilesDir, "playback-queues")
    private fun file(owner: String) = AtomicFile(File(root, digestKey("video-queue", owner) + ".json"))

    fun read(owner: String): VideoQueue? = synchronized(lock) {
        runCatching {
            val data = JSONObject(file(owner).readFully().decodeToString())
            check(data.getString("owner") == owner)
            VideoQueue(data.getJSONArray("videos").objects().map(QueueVideo::from), data.getString("current"),
                data.optBoolean("autoplay"), data.optLong("position").coerceAtLeast(0),
                data.optLong("duration").takeIf { it > 0 }, data.optBoolean("ended"), data.getString("queue"),
                data.optLong("progress_at").takeIf { it > 0 })
        }.getOrNull()
    }

    fun replace(owner: String, queue: VideoQueue): VideoQueue = synchronized(lock) {
        write(owner, queue)
        queue
    }

    fun edit(
        owner: String, expectedId: String, expectedCurrent: String? = null, transform: (VideoQueue) -> VideoQueue,
    ): VideoQueue? = synchronized(lock) {
        val previous = read(owner)?.takeIf { it.id == expectedId && (expectedCurrent == null || it.current == expectedCurrent) }
            ?: return null
        transform(previous).also { if (it != previous) write(owner, it) }
    }

    fun forget(owner: String) = synchronized(lock) { file(owner).delete() }

    private fun write(owner: String, queue: VideoQueue) {
        val record = JSONObject().put("owner", owner).put("queue", queue.id)
            .put("videos", JSONArray(queue.videos.map(QueueVideo::json))).put("current", queue.current)
            .put("autoplay", queue.autoplay).put("position", queue.position).put("duration", queue.duration).put("ended", queue.ended)
            .put("progress_at", queue.progressAt)
        writeAtomic(file(owner).baseFile, record)
        changed.tryEmit(owner)
    }

    companion object {
        val changed = MutableSharedFlow<String>(extraBufferCapacity = 2)
        private val lock = Any()
    }
}

/** Decimal segments sort by length and value without overflowing on long episode numbers. */
internal fun orderQueueVideos(files: List<CloudFile>, parent: String?): List<QueueVideo> = files.asSequence()
    .filter { !it.folder && it.category == FileCategory.Video }.distinctBy(CloudFile::id)
    .map { file -> Triple(file, parts.findAll(file.name.lowercase(Locale.ROOT)).map { it.value }.toList(), file.id) }
    .sortedWith { a, b ->
        for ((left, right) in a.second.zip(b.second)) {
            val compared = if (left[0] in '0'..'9' && right[0] in '0'..'9') {
                val l = left.trimStart('0')
                val r = right.trimStart('0')
                l.length.compareTo(r.length).takeIf { it != 0 } ?: l.compareTo(r)
            } else left.compareTo(right)
            if (compared != 0) return@sortedWith compared
        }
        a.second.size.compareTo(b.second.size).takeIf { it != 0 } ?: a.third.compareTo(b.third)
    }.map { QueueVideo.from(it.first, parent) }.toList()

private val parts = Regex("[0-9]+|[^0-9]+")

/** One transition may consume the end of an episode. Source changes do not reopen its end receipt. */
internal class EpisodeGeneration {
    var value: Long = 0L
        private set
    private var handledEnd = false
    fun changed(): Long { handledEnd = false; return ++value }
    fun acceptEnd(token: Long): Boolean {
        if (token != value || handledEnd) return false
        handledEnd = true
        return true
    }
}

internal data class PlaybackAccess(val owner: String, val stamp: AccountSession?, val generation: Int)

internal class PlaybackQueueSession(
    val access: PlaybackAccess,
    val store: PlaybackQueues,
    private val current: () -> PlaybackAccess?,
    val yieldDownloads: ((Boolean) -> Boolean)? = null,
    private val refresh: (suspend (String, String?, String?) -> JSONObject)? = null,
    private val load: suspend (PlaybackAccess, QueueVideo) -> EpisodeMedia?,
) {
    fun isCurrent() = access == current()
    suspend fun resolve(video: QueueVideo): EpisodeMedia? = load(access, video)

    suspend fun refreshLinks(fileId: String, owner: String?, deviceScope: String?): JSONObject? {
        if (!isCurrent()) throw kotlinx.coroutines.CancellationException()
        val updated = refresh?.invoke(fileId, owner, deviceScope)
        if (!isCurrent()) throw kotlinx.coroutines.CancellationException()
        return updated
    }
}

internal object PlaybackQueueHandoffs {
    private val pending = LinkedHashMap<String, PlaybackQueueSession>()
    fun offer(queue: VideoQueue, session: PlaybackQueueSession) {
        if (pending.size >= 8) pending.remove(pending.keys.first())
        pending[queue.id] = session
    }
    fun take(id: String) = pending.remove(id)
}

internal data class EpisodeMedia(
    val video: QueueVideo,
    val links: JSONObject,
    val start: WatchStart,
    val captions: List<CloudFile>,
    val folderPath: List<Folder>,
    val directory: List<CloudFile> = emptyList(),
    val cacheVersion: String = "",
)
