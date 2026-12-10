package com.snaix.pikpak.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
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
            .putExtra("accountGeneration", (context.applicationContext as? DroidApplication)?.accounts?.current?.value?.generation)
            .putExtra("watchOwner", watchStart.owner)
            .putExtra("watchBaseline", watchStart.baselineMs ?: -1L)
            .putExtra("watchLookup", watchStart.lookupTicket)
            .putExtra("watchLegacyScope", watchStart.legacyScope)
            .putExtra("watchDeviceScope", watchStart.deviceScope)
            .putExtra("watchProcess", WATCH_PROCESS)
            .putExtra("playbackAccountScope", TransferHistory(context).verifiedAccountScope())
            .putExtra("reportWatchProgress", watchStart.verified)
            .putExtra("watchPosition", watchStart.position)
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
