package com.snaix.pikpak.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.snaix.pikpak.workspace.CloudModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.snaix.pikpak.*
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.library.*
import com.snaix.pikpak.transfer.TransferHistory
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal object PlaybackIntents {
    const val CALLING_MINI_HOST = "calling_mini_host"
    val WATCH_PROCESS = UUID.randomUUID().toString()
    internal fun localIntent(context: Context, uri: Uri, title: String) =
        Intent(context, PlaybackActivity::class.java)
            .setData(uri).putExtra("name", title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    internal fun offlineIntent(context: Context, download: OfflineDownload, access: PlaybackAccess) =
        localIntent(context, download.uri, download.name)
            .putExtra("offlineDownload", true)
            .putExtra("id", download.fileId)
            .putExtra("audio", download.audio)
            .putExtra("playbackAccountScope", access.owner)
            .putExtra("accountGeneration", access.stamp?.generation)
            .putExtra("restoreId", access.stamp?.restoreId)

    // A saved activity or mini host needs the current episode, never its temporary links,
    // previous watch-history authorization, folder listings or subtitle download response.
    fun recoveryRoute(source: Intent) = Intent().apply {
        data = source.data
        flags = source.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        for (key in listOf("id", "name", "videoQueue", "playbackParent", "accountGeneration",
                "restoreId", "playbackAccountScope")) putExtra(key, source.getStringExtra(key))
        putExtra("audio", source.getBooleanExtra("audio", false))
        putExtra("offlineDownload", source.getBooleanExtra("offlineDownload", false))
    }

    @Suppress("DEPRECATION")
    suspend fun restore(
        context: PlaybackActivity, model: CloudModel, access: PlaybackAccess, route: Intent,
    ): Intent? {
        val id = route.getStringExtra("id")?.takeIf(String::isNotBlank) ?: return null
        val stamp = access.stamp ?: return null
        if (route.getStringExtra("restoreId") != stamp.restoreId ||
            route.getStringExtra("playbackAccountScope") != access.owner || stamp.account.dataScope != access.owner ||
            model.playbackAccess() != access) return null
        val refreshed = if (route.getBooleanExtra("offlineDownload", false)) {
            val download = model.offlineDownloads(access).firstOrNull { it.fileId == id && it.uri == route.data }
                ?: return null
            if (!withContext(Dispatchers.IO) { download.canOpen(context.contentResolver) }) return null
            offlineIntent(context, download, access)
        } else {
            if (route.data != null) return null
            val video = QueueVideo(id, route.getStringExtra("name").orEmpty(), route.getStringExtra("playbackParent"))
            val media = model.resolveRestoredMedia(access, video, route.getBooleanExtra("audio", false)) ?: return null
            intent(context, media.video.file(), media.links, media.captions, media.folderPath, media.start,
                route.getStringExtra("videoQueue"), cacheVersion = media.cacheVersion)
        }
        if (model.playbackAccess() != access) return null
        context.intent.getParcelableExtra<android.content.ComponentName>(InAppPlayback.EXTRA_HOST)?.let {
            refreshed.putExtra(InAppPlayback.EXTRA_HOST, it)
        }
        return refreshed
    }

    internal fun intent(
        context: Context, file: CloudFile, response: JSONObject,
        subtitles: List<CloudFile>, folderPath: List<Folder> = emptyList(),
        watchStart: WatchStart = WatchStart(0, false),
        queueId: String? = null,
        openedAt: Long? = null,
        cacheVersion: String = file.modified,
    ) =
        Intent(context, PlaybackActivity::class.java)
            .apply { if (context is LibraryDetailActivity) putExtra(CALLING_MINI_HOST, context.componentName) }
            .putExtra("id", file.id)
            .putExtra("videoQueue", queueId)
            .putExtra("playbackOpenedAt", openedAt ?: android.os.SystemClock.elapsedRealtime())
            .putExtra("playbackCacheVersion", cacheVersion)
            .apply {
                val stamp = (context.applicationContext as? DroidApplication)?.accounts?.current?.value
                putExtra("accountGeneration", stamp?.generation)
                putExtra("restoreId", stamp?.restoreId)
            }
            .putExtra("watchOwner", watchStart.owner)
            .putExtra("watchBaseline", watchStart.baselineMs ?: -1L)
            .putExtra("watchLookup", watchStart.lookupTicket)
            .putExtra("watchLegacyScope", watchStart.legacyScope)
            .putExtra("watchDeviceScope", watchStart.deviceScope)
            .putExtra("watchProcess", WATCH_PROCESS)
            .putExtra("playbackAccountScope", TransferHistory(context).verifiedAccountScope())
            .putExtra("reportWatchProgress", watchStart.verified)
            .putExtra("watchPosition", watchStart.position)
            .putExtra("playbackDurationMs", watchStart.durationMs ?: -1L)
            .putExtra("watchWarning", watchStart.warning)
            .putExtra("name", file.name)
            .putExtra("playbackParent", file.parentId ?: folderPath.lastOrNull()?.id)
            .putExtra("audio", file.category == FileCategory.Audio)
            .putExtra("sources", response.toString())
            .putExtra("subtitles", JSONArray(subtitles.map {
                JSONObject().put("id", it.id).put("name", it.name)
            }).toString())
            .putExtra("subtitleFolderPath", JSONArray(folderPath.map {
                JSONObject().put("id", it.id).put("name", it.name)
            }).toString())
}
