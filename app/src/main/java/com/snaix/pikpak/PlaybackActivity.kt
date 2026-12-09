package com.snaix.pikpak

import android.app.PictureInPictureUiState
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.AttributeSet
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.DefaultTrackNameProvider
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID

internal data class PlaybackSource(
    val label: String, val uri: Uri, val sourceLabel: String = label, val mediaId: String? = null,
    val isOriginal: Boolean? = null, val width: Int? = null, val height: Int? = null,
) {
    fun uniqueLabelIn(options: List<PlaybackSource>) = sourceLabel.takeIf { name -> options.count { it.sourceLabel == name } == 1 }

    companion object {
        fun from(data: JSONObject): List<PlaybackSource> = data.optJSONArray("play").objects().mapNotNull { source ->
            val uri = httpsUri(source.stringOrNull("url"))
            if (!source.optBoolean("available") || uri == null) null
            else {
                val sourceLabel = source.optString("label")
                val label = sourceLabel.replace("Original", appString(R.string.ui_original_quality))
                    .replace("Unknown", appString(R.string.ui_other_quality))
                PlaybackSource(label, uri, sourceLabel, source.stringOrNull("media_id")?.takeIf(String::isNotBlank),
                    source.opt("is_original") as? Boolean, source.optInt("width").takeIf { it > 0 },
                    source.optInt("height").takeIf { it > 0 })
            }
        }.distinctBy(PlaybackSource::uri)
    }
}

internal fun List<PlaybackSource>.matchingQuality(
    mediaId: String?, isOriginal: Boolean?, uniqueLabel: String?, uri: Uri? = null,
): PlaybackSource? {
    if (mediaId != null) singleOrNull { it.mediaId == mediaId }?.let { return it }
    val compatible = filter { (mediaId == null || it.mediaId == null) &&
        (isOriginal == null || it.isOriginal == null || it.isOriginal == isOriginal) }
    if (uri != null) compatible.singleOrNull { it.uri == uri }?.let { return it }
    if (isOriginal == true) compatible.singleOrNull { it.isOriginal == true }?.let { return it }
    return uniqueLabel?.let { name -> compatible.singleOrNull { it.sourceLabel == name || it.label == name } }
}

private val sourceResolutionPattern = Regex("""\d+p\b|\b[248]k\b|\d+\s*[×x]\s*\d+""", RegexOption.IGNORE_CASE)

internal fun mediaMime(audio: Boolean, data: JSONObject) = data.stringOrNull("mime")
    ?.takeIf { it.startsWith(if (audio) "audio/" else "video/") }
    ?: if (audio) "audio/*" else "video/*"

internal fun subtitleMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "srt" -> MimeTypes.APPLICATION_SUBRIP
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    "vtt" -> MimeTypes.TEXT_VTT
    "ttml", "dfxp" -> MimeTypes.APPLICATION_TTML
    else -> null
}

private data class CloudSubtitle(val id: String, val name: String)

/** Kept only across the explicit decoder recreation. Signed links and comment bodies stay in memory. */
private data class DecoderPlayback(
    val fileId: String, val localUri: Uri?, val deviceAccount: String?,
    val sources: List<PlaybackSource>, val selected: PlaybackSource,
    val subtitle: MediaItem.SubtitleConfiguration?, val cloudSubtitle: CloudSubtitle?,
    val trackParameters: TrackSelectionParameters, val overlayState: VideoLayerState?,
)

private class DecoderRecreation : ViewModel() {
    var playback: DecoderPlayback? = null
}

@OptIn(UnstableApi::class)
class PlaybackActivity : PrivacyActivity() {
    internal data class Fixture(val storage: Context, val gateway: Gateway)

    internal var fixturePlayback: Fixture? = null
    private val playbackFixture get() = fixturePlayback?.takeIf {
        applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    }
    private val playbackStorage get() = playbackFixture?.storage ?: applicationContext
    private val state = ViewState()
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    private var backgroundAudio: BackgroundAudio.Lease? = null
    private var audioOnlyHidden = false
    private var previousVideoDisabled = false
    private val playbackHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val sleep = Runnable {
        if (playbackIsVisible()) stopBackgroundAudio(pause = true) else closePlayback()
    }
    private var sleepAt: Long? = null
    private var view: PlayerView? = null
    private var gestures: PlaybackGestures? = null
    internal var videoLayer: VideoLayer? = null
        private set
    private var pullMotion: FullVideoPull? = null
    internal val frameHandoff = VideoFrameHandoff(this)
    internal var miniCorner = MiniCorner.BOTTOM_LEFT
    internal var miniOrigin: MiniOrigin? = null
    internal val fullVideoSurface: PlayerView? get() = view
    private var fullscreenOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    private var launchingAnotherScreen = false
    private var exitingPip = false
    private var recoverMiniHost: ComponentName? = null
    private val miniHosts = ArrayList<ComponentName>()
    private val miniHostInstances = mutableMapOf<ComponentName, WeakReference<MiniPlayerHostActivity>>()
    private var openingMiniHost = false
    internal val isCloudPlayback get() = mediaId.isNotEmpty()
    internal val miniPlayer: ExoPlayer get() = player
    internal val miniTitle: String get() = mediaName
    private lateinit var playerRoot: FrameLayout
    private lateinit var playerToolbar: Toolbar
    private lateinit var playerErrorPanel: LinearLayout
    private lateinit var playerErrorText: TextView
    private lateinit var retryButton: Button
    private var controllerVisible = true
    private var transportPopupOpen = false
    private lateinit var qualityAction: MenuItem
    private val qualitySettings by lazy { VideoQualitySettings(playbackStorage.appearancePreferences()) }
    private var pendingRoute: Pair<PlaybackSource, VideoTarget>? = null
    private var routeOnNewSource = false
    private var skipSavedRoute = false
    private var videoPreset = VideoPreset.Native
    private var videoTarget = VideoTarget.Window
    private var frameMultiplier = 1
    private var sharpen = false
    private var appliedSharpen = false
    private var appliedEffect: Anime4kUpscale? = null
    private var appliedInterpolation: FrameInterpolation? = null
    private var diagnostics: PlaybackDiagnostics? = null
    private var diagnosticsForeground = false
    private var outputView: PlayerView? = null
    private val localUpscale get() = videoPreset != VideoPreset.Native
    private val usesVideoEffects get() = localUpscale || frameMultiplier > 1 || sharpen
    private val compactVideo get() = isInPictureInPictureMode || (outputView != null && outputView !== view)
    private val adaptiveQuality = AdaptiveVideoQuality()
    private var qualitySample: QualityCounterSample? = null
    private val sampleVideoQuality = object : Runnable {
        override fun run() {
            if (!shouldSampleVideoQuality()) return
            val next = readQualityCounters()
            val previous = qualitySample
            val protectionActive = videoProcessingProtected()
            if (next != null && previous != null && previous.counters === next.counters) {
                adaptiveQuality.observe(next.rendered - previous.rendered, next.dropped - previous.dropped, protectionActive)
            } else {
                adaptiveQuality.observe(0, 0, protectionActive)
            }
            qualitySample = next
            updateVideoEffect()
            playbackHandler.postDelayed(this, 4_000)
        }
    }
    private val refreshVideoEffect = Runnable {
        if (usesVideoEffects && !isDestroyed && rebuildingPlayback == null) updateVideoEffect()
    }
    private val outputLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        scheduleVideoEffect()
    }
    private var rebuildingPlayback: Bundle? = null
    private var playbackAccount: String? = null
    private val decoderRecreation: DecoderRecreation by viewModels {
        viewModelFactory { initializer { DecoderRecreation() } }
    }
    private lateinit var cloudSubtitleAction: MenuItem
    private lateinit var removeSubtitleAction: MenuItem
    private lateinit var pipAction: MenuItem
    private var sources by state.property<List<PlaybackSource>>(emptyList())
    private var source by state.property<PlaybackSource?>(null)
    private var subtitle by state.property<MediaItem.SubtitleConfiguration?>(null)
    private var fullScreenMode by state.property(false)
    private var controlsLocked = false
    private lateinit var unlockControls: View
    private var timeBar: PlaybackSeekBar? = null
    private var stepTarget: Long? = null
    private var stepRevision = 0
    private val applyStepSeek = Runnable {
        val target = stepTarget
        stepTarget = null
        if (target != null && stepRevision == sourceRevision && !controlsLocked) player.seekTo(target)
    }
    private val lockedBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setControlsLocked(false)
    }
    private val fullscreenBack = object : PreviewBackCallback({ playerRoot }) {
        override fun handleOnBackPressed() {
            restorePreview(animate = false)
            toggleFullscreen(false)
        }
    }
    private var inPip by state.property(false)
    private var enteringPip = false
    private val systemVideoOnly get() = enteringPip || inPip || isInPictureInPictureMode
    private var playerError by state.property<String?>(null)
    private var refreshing by state.property(false)
    private var fetchingSubtitle by state.property(false)
    private var cloudSubtitles: List<CloudSubtitle> = emptyList()
    private var subtitleFolderPath: List<Folder> = emptyList()
    private var subtitleJob: Job? = null
    private var cloudSubtitle: CloudSubtitle? = null
    private var preferSidecar = false
    private val subtitleMemory by lazy { SubtitleMemory(playbackStorage) }
    private var subtitleOptions = SubtitleOptions()
    @Volatile private var subtitleDelayMs = 0
    private var secondSubtitle: SecondSubtitleOverlay? = null
    private var secondSubtitleJob: Job? = null
    private var secondPickerEpisode: Long? = null
    private var activeSecondUri: Uri? = null
    private var activeSecondName: String? = null
    private val chooseSecondSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val expected = secondPickerEpisode
        secondPickerEpisode = null
        if (uri != null && expected == episodeGeneration.value && ownsPlaybackData()) {
            val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
            if (!supportsSecondSubtitle(name) || uri == subtitle?.uri) {
                Toast.makeText(this, R.string.subtitle_second_unsupported, Toast.LENGTH_SHORT).show()
            } else loadSecondSubtitle(uri, name, remember = true)
        }
    }

    private var playbackAccountSession: AccountSession? = null
    private var offlinePositions: OfflinePositions? = null
    private val offlinePlayback get() = offlinePositions != null
    private var progressEndpoint: PlaybackEndpoint? = null
    private var handsetProgress: PlaybackEndpoint.Lease? = null
    private var rebindProgressAfterLock = false
    private val subtitleApi: Gateway by lazy {
        val app = application as DroidApplication
        playbackFixture?.gateway ?: CloudApi(app, app.accounts).boundTo(playbackAccountSession)
    }
    private var resumeOnStart = false
    private val wantsPlayback: Boolean get() = player.playWhenReady || resumeOnStart
    private var audio = false
    private var mediaName = ""
    private var mediaId = ""
    private var mime = "video/*"
    private val attemptedSources = mutableSetOf<Uri>()
    private var refreshedLinks = false
    @Volatile private var sourceRevision = 0
    private var readScope: PlaybackReadScope? = null
    private var cacheVersion = ""
    private var openedAt: Long? = null
    private val networkMetrics by lazy { PlaybackNetworkMetrics(this) }
    internal fun playbackNetworkSamples() = networkMetrics.snapshot()
    private var networkFailure: StreamFailure? = null
    private var defaultNetwork: Network? = null
    private var observingNetwork = false
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val connectivityEvents = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            window.decorView.post {
                if (isFinishing || !observingNetwork || connectivity?.activeNetwork != network) return@post
                val changed = defaultNetwork != network
                defaultNetwork = network
                val active = source ?: return@post
                if (changed && playbackIsVisible() && active.uri.scheme == "https" && !refreshing &&
                    (networkFailure in setOf(StreamFailure.Offline, StreamFailure.Timeout) ||
                        player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)) {
                    prepare(active, playbackPosition(), wantsPlayback, PlaybackMilestone.NetworkSwitch)
                }
            }
        }

        override fun onLost(network: Network) {
            window.decorView.post { if (defaultNetwork == network) defaultNetwork = null }
        }
    }

    private var prioritySession: TransferSession? = null
    private val downloadPriority = PlaybackDownloadPriority(::holdDownloads)
    private val checkPlaybackPriority = object : Runnable {
        override fun run() {
            val active = !appLocked && playbackIsVisible() && source?.uri?.scheme == "https" &&
                player.playWhenReady && player.playbackState in setOf(Player.STATE_BUFFERING, Player.STATE_READY)
            downloadPriority.update(SystemClock.elapsedRealtime(), active,
                player.playbackState == Player.STATE_BUFFERING,
                player.playbackState == Player.STATE_READY && player.isPlaying && hasRecoveryBuffer())
            if (active) window.decorView.postDelayed(this, 200)
        }
    }
    internal var episodeWork: PlaybackWork? = null
        private set
    private val episodeSkips by lazy { EpisodeSkips(playbackStorage) }
    private val playbackMarks by lazy { PlaybackMarkStore(playbackStorage) }
    private val markAccount by lazy { TransferHistory(playbackStorage) }
    private val playbackLoop = PlaybackLoop()
    private val localVideoTools by lazy { PlaybackExportActions(this) }
    private val skipState = EpisodeSkipState()
    private var skipRules = EpisodeSkipRules()
    private var automaticSeek: Long? = null
    private var skipMessage: com.google.android.material.snackbar.Snackbar? = null
    private val checkSkips = object : Runnable {
        override fun run() {
            if (!::player.isInitialized || !player.isPlaying || isFinishing || appLocked) return
            if (sourceReady && !switchingEpisode && playbackIsVisible() && timeBar?.isScrubbing != true) {
                val position = player.currentPosition
                if (playbackLoop.range != null) {
                    if (!ownsMarks()) playbackLoop.stop()
                    else playbackLoop.repeat(position, player.duration)?.let(player::seekTo)
                    if (playbackLoop.range != null) {
                        playerRoot.postDelayed(this, 40L)
                        return
                    }
                }
                skipState.skip(position, player.duration, skipRules)?.let { range ->
                    val target = minOf(range.end, player.duration - 1_000L).coerceAtLeast(position + 1L)
                    if (target < player.duration) {
                        val episode = episodeGeneration.value
                        val revision = sourceRevision
                        automaticSeek = target
                        player.seekTo(target)
                        skipMessage?.dismiss()
                        skipMessage = com.google.android.material.snackbar.Snackbar
                            .make(playerRoot, if (range == skipRules.intro) R.string.skip_intro_done else R.string.skip_outro_done,
                                com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                            .setAction(R.string.skip_undo) {
                                if (!appLocked && episode == episodeGeneration.value && revision == sourceRevision &&
                                    playbackLoop.range == null && InAppPlayback.isCurrent(this@PlaybackActivity)) {
                                    skipState.cancel()
                                    automaticSeek = position
                                    player.seekTo(position)
                                }
                            }.also { it.show() }
                    }
                }
            }
            if (::playerRoot.isInitialized && (playbackLoop.range != null || skipRules.intervals.isNotEmpty())) {
                playerRoot.postDelayed(this, if (playbackLoop.range != null) 40L else 200L)
            }
        }
    }

    private val episodeGeneration = EpisodeGeneration()
    private var sourceListener: Player.Listener? = null
    private var episodeJob: Job? = null
    private var queueSession: PlaybackQueueSession? = null
    private var videoQueue by state.property<VideoQueue?>(null)
    private var switchingEpisode by state.property(false)
    private var subtitlePickerEpisode: Long? = null
    private lateinit var queueAction: MenuItem
    private lateinit var previousEpisodeAction: MenuItem
    private lateinit var nextEpisodeAction: MenuItem
    private var preparedPosition = 0L
    private var sourceReady = false
    private var refreshJob: Job? = null

    private var watchSession: WatchReporter? = null
    private var olderCoreScope: String? = null
    private val watchHistory by lazy { WatchHistory(playbackStorage) }
    private var watchTimer: Job? = null
    private var hasPlayed = false
    private val pipSupported get() = !audio && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private val chooseSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val episode = subtitlePickerEpisode
        subtitlePickerEpisode = null
        if (uri != null && ::player.isInitialized && episode == episodeGeneration.value) importSubtitle(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedTheme()
        super.onCreate(savedInstanceState)
        if (appLocked) {
            // A restored player must not resolve or start media in a locked process.
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
            return
        }
        inPip = isInPictureInPictureMode
        InAppPlayback.takeRecovery()?.let(::setIntent)
        val generation = intent.getStringExtra("accountGeneration")
        if (generation != null) {
            playbackAccountSession = (application as DroidApplication).accounts.current.value
                ?.takeIf { it.generation == generation }
            if (playbackAccountSession == null) {
                finish()
                return
            }
        }
        mediaId = intent.getStringExtra("id").orEmpty()
        openedAt = intent.getLongExtra("playbackOpenedAt", -1L).takeIf { it >= 0 }
        intent.removeExtra("playbackOpenedAt")
        cacheVersion = intent.getStringExtra("playbackCacheVersion").orEmpty()
        mediaName = intent.getStringExtra("name").orEmpty()
        audio = intent.getBooleanExtra("audio", false)
        cloudSubtitles = runCatching { JSONArray(intent.getStringExtra("subtitles") ?: "[]") }
            .getOrNull().objects().map { CloudSubtitle(it.getString("id"), it.getString("name")) }
        subtitleFolderPath = runCatching { JSONArray(intent.getStringExtra("subtitleFolderPath") ?: "[]") }
            .getOrNull().objects().map { Folder(it.getString("id"), it.getString("name")) }
        val data = runCatching { JSONObject(intent.getStringExtra("sources").orEmpty()) }.getOrNull()
        val local = intent.data?.takeIf { it.scheme in setOf("content", "android.resource") }
        val currentAccount = TransferHistory(playbackStorage).verifiedAccountScope()
        playbackAccount = intent.getStringExtra("playbackAccountScope") ?: currentAccount
        if (intent.getBooleanExtra("offlineDownload", false)) {
            if (local?.scheme != "content" || mediaId.isBlank() || currentAccount == null ||
                playbackAccountSession?.account?.dataScope != currentAccount || playbackAccount != currentAccount) {
                finish()
                return
            }
            offlinePositions = OfflinePositions(playbackStorage, currentAccount)
        }
        val retained = decoderRecreation.playback.also { decoderRecreation.playback = null }?.takeIf {
            it.fileId == mediaId && it.localUri == local
        }
        if (retained != null && retained.deviceAccount != currentAccount) {
            finish()
            return
        }
        val playable = retained?.sources ?: local?.let { listOf(PlaybackSource(getString(R.string.ui_local_file), it, "local-file")) }
            ?: data?.let(PlaybackSource::from).orEmpty()
        if (playable.isEmpty()) {
            finish()
            return
        }
        InAppPlayback.register(this)
        val restored = (intent.getBundleExtra(InAppPlayback.EXTRA_RECOVER) ?: savedInstanceState)?.takeIf {
            !it.containsKey("episodeFile") || it.getString("episodeFile") == mediaId
        }
        val queueId = intent.getStringExtra("videoQueue")
        if (queueId != null && !audio) {
            val offered = PlaybackQueueHandoffs.take(queueId)
            val linked = offered ?: (application as DroidApplication).cloudModel.playbackQueueSession()
                ?.takeIf { playbackAccountSession != null && it.access.stamp == playbackAccountSession }
            linked?.takeIf(PlaybackQueueSession::isCurrent)?.let { attachQueue(it, queueId) }
        }
        readEpisodeWork(intent.getStringExtra("playbackParent"))
        skipState.restore(restored, skipRules)
        readSubtitleOptions()
        if (restored?.getBoolean("subtitlePickerOpen") == true) subtitlePickerEpisode = episodeGeneration.value
        if (restored?.getBoolean("secondPickerOpen") == true) secondPickerEpisode = episodeGeneration.value
        val owner = intent.getStringExtra("watchOwner")
        if (local == null && mediaId.isNotBlank() && owner != null) {
            val verified = intent.getBooleanExtra("reportWatchProgress", false) &&
                intent.getStringExtra("watchProcess") == WATCH_PROCESS
            val start = WatchStart(restored?.getLong("position") ?: intent.getLongExtra("watchPosition", 0L),
                verified, owner = owner, baselineMs = intent.getLongExtra("watchBaseline", -1L).takeIf { it >= 0 },
                lookupTicket = intent.getStringExtra("watchLookup"))
            watchSession = WatchReporter(playbackStorage, subtitleApi, owner, mediaId, start)
        } else if (local == null && mediaId.isNotBlank()) {
            olderCoreScope = intent.getStringExtra("watchLegacyScope")?.takeIf { it == TransferHistory(playbackStorage).verifiedAccountScope() }
        }
        miniCorner = MiniCorner.entries.firstOrNull { it.name == restored?.getString("miniCorner") }
            ?: MiniCorner.BOTTOM_LEFT
        @Suppress("DEPRECATION")
        val returningTo = intent.getParcelableExtra<ComponentName>(InAppPlayback.EXTRA_HOST)
        recoverMiniHost = returningTo?.takeIf { it.packageName == packageName }
        @Suppress("DEPRECATION")
        val priorHosts = restored?.getParcelableArrayList<ComponentName>("miniHosts")
            ?: listOfNotNull(restored?.getParcelable<ComponentName>("miniHost"))
        miniHosts.addAll(priorHosts.filter { it.packageName == packageName })
        @Suppress("DEPRECATION")
        val callingHost = intent.getParcelableExtra<ComponentName>(CALLING_MINI_HOST)
        if (miniHosts.isEmpty() && callingHost?.packageName == packageName) miniHosts.add(callingHost)
        intent.removeExtra(InAppPlayback.EXTRA_RECOVER)
        intent.removeExtra(InAppPlayback.EXTRA_HOST)
        sources = playable
        mime = mediaMime(audio, data ?: JSONObject())
        val barStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(barStyle, barStyle)

        val renderers = SubtitleRenderers(this) { subtitleDelayMs }.setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(this, renderers)
            .setLoadControl(DefaultLoadControl.Builder()
                .setBufferDurationsMsForStreaming(10_000, 24_000, 1_250, 2_000)
                .setTargetBufferBytes(24 * 1024 * 1024).build())
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build()
        val restoredMode = restored?.getString("videoPreset").let { if (it == "Efficient") VideoPreset.PowerSave.name else it }
        videoPreset = if (audio) VideoPreset.Native else VideoPreset.entries.firstOrNull {
            it.name == restoredMode
        } ?: if (restored?.getBoolean("upscale") == true) VideoPreset.Balanced else VideoPreset.Native
        videoTarget = VideoTarget.read(restored?.getString("videoTarget")) ?: VideoTarget.Window
        frameMultiplier = if (audio) 1 else restored?.getInt("frameMultiplier", qualitySettings.frameMultiplier)
            ?: qualitySettings.frameMultiplier
        sharpen = !audio && (restored?.getBoolean("sharpen", qualitySettings.sharpen) ?: qualitySettings.sharpen)
        skipSavedRoute = restored?.getBoolean("skipSavedRoute") == true
        if (usesVideoEffects) updateVideoEffect()
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            private fun current(event: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime): Boolean =
                event.windowIndex in 0 until event.timeline.windowCount &&
                    event.timeline.getWindow(event.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem
                        .localConfiguration?.tag == sourceRevision

            override fun onRenderedFirstFrame(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long,
            ) {
                if (current(eventTime)) networkMetrics.rendered(sourceRevision, renderTimeMs)
            }

            override fun onLoadError(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
                error: java.io.IOException,
                wasCanceled: Boolean,
            ) {
                if (current(eventTime) && !wasCanceled && mediaLoadData.trackType != C.TRACK_TYPE_TEXT) {
                    networkMetrics.noteReadFailure(sourceRevision)
                }
            }

            override fun onVideoInputFormatChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                if (!current(eventTime)) return
                if (usesVideoEffects && (format.drmInitData != null || androidx.media3.common.ColorInfo.isTransferHdr(format.colorInfo))) {
                    skipSavedRoute = true
                    selectVideoProcessing(VideoPreset.Native, videoTarget, 1, false)
                } else if (videoPreset == VideoPreset.Auto) {
                    adaptiveQuality.interrupt()
                    syncVideoQualitySampling()
                    scheduleVideoEffect()
                }
            }
        })
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        session = MediaSession.Builder(this, player).setId("pikpak-${UUID.randomUUID()}")
            .setCallback(object : MediaSession.Callback {
                override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int =
                    if (!appLocked && InAppPlayback.isCurrent(this@PlaybackActivity) &&
                        (playbackIsVisible() || backgroundAudioActive())) androidx.media3.session.SessionResult.RESULT_SUCCESS
                    else androidx.media3.session.SessionResult.RESULT_ERROR_PERMISSION_DENIED
            }).build()

        val previousLabel = restored?.getString("quality")
        val matching = retained?.selected ?: restored?.let { snapshot ->
            val original = if (snapshot.containsKey("qualityOriginal")) snapshot.getBoolean("qualityOriginal") else null
            playable.matchingQuality(snapshot.getString("qualityId"), original,
                previousLabel.takeIf { snapshot.getBoolean("qualityLabelUnique", true) })
        }
        val selected = matching ?: playable.first()
        if (matching == null && previousLabel != null) announceQualityFallback(selected)
        val position = restored?.getLong("position") ?: offlinePositions?.read(mediaId)
            ?: intent.getLongExtra("watchPosition", 0L)
        bindHandsetProgress(position)
        val warning = intent.getIntExtra("watchWarning", 0)
        if (warning != 0 && restored == null) Toast.makeText(this, warning, Toast.LENGTH_LONG).show()
        val savedCaptionName = restored?.getString("subtitleName")
        val savedCaptionId = restored?.getString("subtitleFileId")
        if (restored != null) {
            // Format.toBundle() omits container metadata. Keep the exact track groups for
            // a live decoder switch so embedded caption and audio overrides still match.
            (retained?.trackParameters ?: restored.getBundle("trackParameters")?.let(TrackSelectionParameters::fromBundle))
                ?.let { player.trackSelectionParameters = it }
            preferSidecar = restored.getBoolean("preferSidecar")
            player.setPlaybackSpeed(restored.getFloat("speed", 1f))
            val localCaption = restored.getString("subtitleUri")?.let(Uri::parse)
            if (retained?.subtitle != null) {
                subtitle = retained.subtitle
                cloudSubtitle = retained.cloudSubtitle
            } else if (localCaption?.scheme == "content" && savedCaptionName != null &&
                (!offlinePlayback || hasSubtitleGrant(localCaption))) {
                subtitleMime(savedCaptionName)?.let { subtitle = sidecarConfig(localCaption, savedCaptionName, it) }
            }
        }
        restoreLocalSubtitle()
        configureSubtitleTracks(reset = restored == null)
        showPlayer()
        val priorSecond = restored?.getString("activeSecondUri")?.let(Uri::parse)
        val priorSecondName = restored?.getString("activeSecondName")
        if (priorSecond?.scheme == "content" && priorSecondName != null) {
            loadSecondSubtitle(priorSecond, priorSecondName, remember = false)
        } else restoreSecondSubtitle()
        videoLayer?.restore(restored, retained?.overlayState)
        if (restored?.getBoolean("fullscreen") == true) {
            toggleFullscreen(true, restored.getInt("orientation", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE))
        }
        load(selected, position, restored?.getBoolean("playing", true) ?: true)
        if (restored?.getBoolean("upscaleRepark") == true) InAppPlayback.park(this)
        if (cloudSubtitle == null && savedCaptionId != null && savedCaptionName != null) {
            attachCloudSubtitle(CloudSubtitle(savedCaptionId, savedCaptionName), preferSidecar, remember = false)
        } else restoreCloudSubtitle()
        onBackPressedDispatcher.addCallback(this, fullscreenBack)
        onBackPressedDispatcher.addCallback(this, lockedBack)
    }

    private fun attachQueue(linked: PlaybackQueueSession, id: String) {
        val owner = linked.access.owner
        val saved = linked.store.read(owner)?.takeIf { it.current == mediaId && it.id == id } ?: return
        queueSession = linked
        videoQueue = saved
        lifecycleScope.launch {
            PlaybackQueues.changed.collect { changedOwner ->
                if (changedOwner == owner && isQueueOwner(linked)) {
                    videoQueue = linked.store.read(owner)?.takeIf { it.id == id && it.current == mediaId }
                }
            }
        }
    }

    private fun isQueueOwner(linked: PlaybackQueueSession) =
        queueSession === linked && linked.isCurrent() && InAppPlayback.isCurrent(this) && !appLocked && !isFinishing

    private fun editQueue(update: (VideoQueue) -> VideoQueue): VideoQueue? {
        val linked = queueSession?.takeIf(::isQueueOwner) ?: return null
        val expected = videoQueue ?: return null
        return try {
            linked.store.edit(linked.access.owner, expected.id, mediaId, update)?.also { videoQueue = it }
        } catch (_: Exception) {
            Toast.makeText(this, R.string.queue_save_failed, Toast.LENGTH_SHORT).show()
            null
        }
    }

    private fun changeEpisode(direction: Int, selectedId: String? = null, fromEnd: Boolean = false) {
        val linked = queueSession?.takeIf(::isQueueOwner) ?: return
        val selected = videoQueue ?: return
        if (episodeJob?.isActive == true || rebuildingPlayback != null) return
        val candidates = if (selectedId == null) selected.around(direction)
            else selected.videos.filter { it.id == selectedId && it.id != mediaId }
        if (candidates.isEmpty()) return
        val from = episodeGeneration.value
        val requestedAt = SystemClock.elapsedRealtime()
        switchingEpisode = true
        episodeJob = lifecycleScope.launch {
            var skipped = 0
            try {
                // Dispatching the next media source from a Media3 end callback is reentrant.
                yield()
                for (entry in candidates) {
                    if (from != episodeGeneration.value || !isQueueOwner(linked) ||
                        fromEnd && videoQueue?.autoplay != true) return@launch
                    val next = linked.resolve(entry)
                    if (from != episodeGeneration.value || !isQueueOwner(linked) || videoQueue?.id != selected.id ||
                        fromEnd && videoQueue?.autoplay != true) {
                        WatchLookups.discard(next?.start?.lookupTicket)
                        return@launch
                    }
                    if (next == null) {
                        skipped++
                        continue
                    }
                    if (activateEpisode(next, selected.id, requestedAt)) {
                        if (skipped > 0) Toast.makeText(this@PlaybackActivity, getString(R.string.queue_skipped, skipped), Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    WatchLookups.discard(next.start.lookupTicket)
                }
                Toast.makeText(this@PlaybackActivity, R.string.queue_no_available, Toast.LENGTH_SHORT).show()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (from == episodeGeneration.value && isQueueOwner(linked)) {
                    Toast.makeText(this@PlaybackActivity, error.message ?: getString(R.string.queue_no_available), Toast.LENGTH_LONG).show()
                }
            } finally {
                switchingEpisode = false
                if (fromEnd && from == episodeGeneration.value && player.playbackState == Player.STATE_ENDED) {
                    retireBackgroundAtEnd()
                }
            }
        }
    }

    private fun activateEpisode(next: EpisodeMedia, queueId: String, requestedAt: Long): Boolean {
        val playable = PlaybackSource.from(next.links)
        if (playable.isEmpty()) return false
        savePosition()
        val updated = editQueue { queue ->
            if (queue.id != queueId || queue.videos.none { it.id == next.video.id }) queue
            else queue.playing(next.video, next.start.position)
        }?.takeIf { it.current == next.video.id } ?: return false
        episodeGeneration.changed()
        playbackLoop.stop()
        localVideoTools.cancel()
        gestures?.resetMedia()
        setControlsLocked(false)
        sourceRevision++
        sourceListener?.let(player::removeListener)
        watchTimer?.cancel()
        readScope?.cancel()
        subtitleJob?.cancel()
        subtitleJob = null
        fetchingSubtitle = false
        subtitlePickerEpisode = null
        secondPickerEpisode = null
        secondSubtitleJob?.cancel()
        secondSubtitle?.track = null
        activeSecondName = null
        activeSecondUri = null
        skipMessage?.dismiss()
        skipState.reset()
        automaticSeek = null
        subtitle = null
        preferSidecar = false
        cloudSubtitle = null
        cloudSubtitles = next.captions.map { CloudSubtitle(it.id, it.name) }
        subtitleFolderPath = next.folderPath
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        pendingRoute = null
        routeOnNewSource = true
        skipSavedRoute = false
        frameHandoff.clear()
        player.stop()
        watchSession?.retire()
        mediaId = next.video.id
        mediaName = next.video.title
        bindHandsetProgress(next.start.position)
        readEpisodeWork(next.video.parent)
        clearEpisodeOverlay(next.video.title, next.video.id)
        cacheVersion = next.cacheVersion
        openedAt = requestedAt
        mime = mediaMime(false, next.links)
        hasPlayed = false
        videoQueue = updated
        setIntent(intent(playbackStorage, next.video.file(), next.links, next.captions, next.folderPath, next.start, queueId,
            cacheVersion = cacheVersion).putExtra("accountGeneration", playbackAccountSession?.generation))
        readSubtitleOptions()
        restoreLocalSubtitle()
        configureSubtitleTracks(reset = true)
        view?.let(::applyCaptionAppearance)
        val start = next.start
        watchSession = start.owner?.let { WatchReporter(playbackStorage, subtitleApi, it, mediaId, start) }
        olderCoreScope = start.legacyScope?.takeIf { it == playbackAccount }
        source = null
        sources = playable
        playerToolbar.title = mediaName
        load(playable.first(), start.position, autoPlay = true)
        restoreSecondSubtitle()
        restoreCloudSubtitle()
        return true
    }

    private fun clearEpisodeOverlay(title: String, id: String) { videoLayer?.changeMedia(title, id) }

    private fun showQueue() {
        val entries = videoQueue ?: return
        AlertDialog.Builder(this).setTitle(R.string.queue_title)
            .setSingleChoiceItems(entries.videos.map(QueueVideo::title).toTypedArray(), entries.currentIndex) { dialog, i ->
                dialog.dismiss()
                showQueueItem(entries.videos[i])
            }
            .setNeutralButton(if (entries.autoplay) R.string.queue_disable_auto else R.string.queue_enable_auto) { _, _ ->
                if (editQueue { it.copy(autoplay = !it.autoplay) } != null) showQueue()
            }
            .setNegativeButton(R.string.ui_close, null).show()
    }

    private fun showQueueItem(video: QueueVideo) {
        val queue = videoQueue ?: return
        val index = queue.videos.indexOfFirst { it.id == video.id }
        if (index < 0) return
        val options = buildList<Pair<Int, () -> Unit>> {
            if (video.id != queue.current) add(R.string.ui_play to { changeEpisode(1, selectedId = video.id) })
            if (index > 0) add(R.string.queue_move_up to { editQueue { it.moving(video, -1) }; showQueue() })
            if (index < queue.videos.lastIndex) add(R.string.queue_move_down to { editQueue { it.moving(video, 1) }; showQueue() })
            if (video.id != queue.current) add(R.string.queue_remove to { editQueue { it.without(video) }; showQueue() })
        }
        if (options.isEmpty()) { showQueue(); return }
        AlertDialog.Builder(this).setTitle(video.title)
            .setItems(options.map { getString(it.first) }.toTypedArray()) { _, i -> options[i].second() }
            .setNegativeButton(R.string.queue_title) { _, _ -> showQueue() }.show()
    }

    private fun installSourceListener(revision: Int, episode: Long) {
        val listener = object : Player.Listener {
            fun active(): Boolean = revision == sourceRevision && episode == episodeGeneration.value && !isFinishing
                && player.currentMediaItem?.mediaId == mediaId
            fun recordOriginalTracks(tracks: Tracks) {
                if (source?.isOriginal != true || player.currentMediaItem?.localConfiguration?.tag != revision || !ownsPlaybackData()) return
                val owner = verifiedPlaybackOwner() ?: return
                val key = OriginalMediaKey.of(owner, mediaId, cacheVersion) ?: return
                val embeddedOnly = subtitle == null
                OriginalTracks.read(tracks, player.duration, embeddedOnly)?.let {
                    LibraryOriginalFormats.remember(key, it, embeddedOnly)
                }
            }
            override fun onEvents(player: Player, events: Player.Events) {
                if (!active()) return
                videoLayer?.view?.invalidate()
                secondSubtitle?.refresh()
                if (events.containsAny(Player.EVENT_VIDEO_SIZE_CHANGED, Player.EVENT_TRACKS_CHANGED)) {
                    updateMenu()
                    scheduleVideoEffect()
                }
                if (events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)) scheduleVideoEffect()
                if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_TRACKS_CHANGED, Player.EVENT_VIDEO_SIZE_CHANGED)) {
                    diagnostics?.resetMeasurement()
                }
                if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) && videoPreset == VideoPreset.Auto) {
                    adaptiveQuality.interrupt()
                    syncVideoQualitySampling()
                }
                if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                    updateDurationVisibility()
                }
                if (events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_IS_PLAYING_CHANGED)) {
                    networkMetrics.buffering(revision, player.playbackState, player.playWhenReady)
                    updateDownloadPriority()
                }
                if (events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_VIDEO_SIZE_CHANGED, Player.EVENT_PLAYER_ERROR)) updatePipParams()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
            ) {
                if (!active() || reason != Player.DISCONTINUITY_REASON_SEEK) return
                networkMetrics.seek(revision)
                val markSeek = playbackLoop.userSeek(newPosition.positionMs)
                if (markSeek && automaticSeek != newPosition.positionMs) {
                    skipState.userSeek(oldPosition.positionMs, newPosition.positionMs, skipRules)
                }
                automaticSeek = null
                if (!sourceReady) preparedPosition = newPosition.positionMs
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!active()) return
                if (playbackState == Player.STATE_READY && !sourceReady) {
                    sourceReady = true
                    recordOriginalTracks(player.currentTracks)
                    window.decorView.post { if (active()) applySavedRouting() }
                    val tracks = player.currentTracks
                    if (!audio && tracks.containsType(C.TRACK_TYPE_VIDEO) &&
                        !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)
                    ) {
                        recoverPlayback(getString(R.string.ui_decode_quality_failed))
                    }
                }
                updateMenu()
                if (playbackState == Player.STATE_ENDED) {
                    if (repeatingAtEnd()) {
                        playbackLoop.repeat(player.duration, player.duration)?.let(player::seekTo)
                        return
                    }
                    savePosition()
                    if (episodeGeneration.acceptEnd(episode)) {
                        val queue = videoQueue
                        if (queue?.autoplay == true && queue.currentIndex < queue.videos.lastIndex &&
                            queueSession?.let(::isQueueOwner) == true) {
                            changeEpisode(1, fromEnd = true)
                        } else retireBackgroundAtEnd()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!active()) return
                val failure = classifyStreamFailure(error)
                networkFailure = failure
                networkMetrics.failed(revision, failure)
                updateDownloadPriority()
                if (failure == StreamFailure.Range) {
                    playerError = getString(R.string.stream_range_unavailable)
                    return
                }
                if (usesVideoEffects && (error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED)) {
                    android.util.Log.w("Playback", "Retrying with direct video output", error)
                    Toast.makeText(this@PlaybackActivity, R.string.playback_upscale_fallback, Toast.LENGTH_LONG).show()
                    skipSavedRoute = true
                    selectVideoProcessing(VideoPreset.Native, videoTarget, 1, false)
                    return
                }
                val httpError = error.cause as? HttpDataSource.HttpDataSourceException
                val sidecar = subtitle
                if (sidecar != null && httpError?.dataSpec?.uri == sidecar.uri) {
                    recoverPlayback(getString(R.string.ui_external_subtitle_failed), withoutSubtitle = true)
                    return
                }
                when (error.errorCode) {
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    PlaybackException.ERROR_CODE_DECODING_FAILED -> recoverPlayback(getString(R.string.ui_decode_quality_failed))
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ->
                        recoverPlayback(getString(R.string.ui_media_format_failed))
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
                        val status = (httpError as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                        recoverPlayback(getString(R.string.ui_play_link_unavailable), refreshLinks = status in setOf(401, 403, 410))
                    }
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> playerError = getString(R.string.ui_play_connection_failed)
                    else -> playerError = getString(R.string.ui_play_failed)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!active() || playWhenReady) return
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                    resumeOnStart = false
                    episodeJob?.cancel()
                    stopBackgroundAudio(pause = false)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!active()) return
                watchTimer?.cancel()
                scheduleEpisodeSkipping(isPlaying)
                if (isPlaying) hasPlayed = true
                if (isPlaying && (watchSession != null || olderCoreScope != null || videoQueue != null || offlinePlayback)) {
                    watchTimer = lifecycleScope.launch {
                        while (true) {
                            delay(15_000)
                            if (!active()) break
                            savePosition()
                        }
                    }
                } else savePosition()
                if (isPlaying && !audio) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!active()) return
                recordOriginalTracks(tracks)
                if (preferSidecar) selectSidecarTrack(tracks)
                else if (subtitleOptions.choice == SubtitleChoice.Embedded) restoreEmbeddedSubtitle(tracks)
                val captions = view?.findViewById<ImageView>(R.id.playback_subtitles) ?: return
                val context = captions.context
                captions.setColorFilter(if (tracks.isTypeSelected(C.TRACK_TYPE_TEXT)) context.accentColor(Color.WHITE)
                    else context.themeColor(android.R.attr.textColorPrimary, Color.WHITE))
            }
        }
        sourceListener = listener
        player.addListener(listener)
    }

    internal fun playbackSnapshot() = Bundle().apply {
        if (::player.isInitialized) {
            videoLayer?.save(this)
            skipState.save(this)
            putString("episodeFile", mediaId)
            putBoolean("subtitlePickerOpen", subtitlePickerEpisode == episodeGeneration.value)
            putBoolean("secondPickerOpen", secondPickerEpisode == episodeGeneration.value)
            putString("activeSecondUri", activeSecondUri?.toString())
            putString("activeSecondName", activeSecondName)
            putLong("position", playbackPosition())
            putBoolean("playing", wantsPlayback)
            putBoolean("skipSavedRoute", skipSavedRoute)
            putString("videoPreset", videoPreset.name)
            putInt("frameMultiplier", frameMultiplier)
            putBoolean("sharpen", sharpen)
            putString("videoTarget", videoTarget.name)
            putString("quality", source?.sourceLabel)
            putString("qualityId", source?.mediaId)
            source?.let { current ->
                putBoolean("qualityLabelUnique", current.uniqueLabelIn(sources) != null)
                current.isOriginal?.let { putBoolean("qualityOriginal", it) }
            }
            putFloat("speed", player.playbackParameters.speed)
            putBoolean("fullscreen", fullScreenMode)
            putInt("orientation", fullscreenOrientation)
            putString("miniCorner", miniCorner.name)
            putParcelableArrayList("miniHosts", ArrayList(miniHosts))
            putBundle("trackParameters", player.trackSelectionParameters.toBundle())
            putBoolean("preferSidecar", preferSidecar)
            putString("subtitleName", cloudSubtitle?.name ?: subtitle?.label)
            putString("subtitleFileId", cloudSubtitle?.id)
            if (cloudSubtitle == null) putString("subtitleUri", subtitle?.uri?.toString())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putAll(rebuildingPlayback ?: playbackSnapshot())
        super.onSaveInstanceState(outState)
    }

    internal fun videoOutput(surface: PlayerView?) {
        if (outputView !== surface) {
            outputView?.removeOnLayoutChangeListener(outputLayout)
            outputView = surface
            surface?.addOnLayoutChangeListener(outputLayout)
        }
        secondSubtitle?.attach(surface)
        scheduleVideoEffect()
        refreshDiagnostics()
    }

    private fun refreshDiagnostics() {
        val panel = diagnostics ?: return
        val prefs = appearancePreferences()
        val enabled = diagnosticsForeground && !compactVideo && prefs.getBoolean(DeveloperOptions.ENABLED, false)
        panel.showDiagnostics(
            enabled && prefs.getBoolean(DeveloperOptions.SOURCE_INFO, false),
            enabled && prefs.getBoolean(DeveloperOptions.PLAYBACK_STATS, false),
        )
    }

    private fun diagnosticsProcessingStatus(): String {
        if (frameMultiplier <= 1) return getString(R.string.developer_interpolation_off)
        val status = source?.let { interpolationStatus(qualityInput(it), frameMultiplier) }
            ?: getString(R.string.video_processing_waiting)
        return getString(R.string.developer_interpolation_status, frameInterpolationLabel(frameMultiplier), status)
    }

    private fun scheduleVideoEffect() {
        val root = outputView ?: return
        root.removeCallbacks(refreshVideoEffect)
        if (usesVideoEffects) root.postDelayed(refreshVideoEffect, 250)
    }

    private class QualityCounterSample(val counters: androidx.media3.exoplayer.DecoderCounters, val rendered: Int, val dropped: Int)

    private fun readQualityCounters(): QualityCounterSample? = player.videoDecoderCounters?.let {
        it.ensureUpdated()
        QualityCounterSample(it, it.renderedOutputBufferCount, it.droppedBufferCount)
    }

    private fun shouldSampleVideoQuality(): Boolean =
        videoPreset == VideoPreset.Auto && player.isPlaying && rebuildingPlayback == null && !isFinishing && !isDestroyed

    private fun syncVideoQualitySampling() {
        playbackHandler.removeCallbacks(sampleVideoQuality)
        qualitySample = null
        if (!shouldSampleVideoQuality()) return
        qualitySample = readQualityCounters()
        playbackHandler.postDelayed(sampleVideoQuality, 4_000)
    }

    private fun videoProcessingProtected(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        return compactVideo || power.isPowerSaveMode ||
            (Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE)
    }

    private fun effectForWindow(): Pair<Anime4kUpscale, Boolean> {
        val format = player.videoFormat
        val rotated = format?.rotationDegrees in listOf(90, 270)
        val display = resources.displayMetrics
        val width = outputView?.width?.takeIf { it > 1 } ?: display.widthPixels
        val height = outputView?.height?.takeIf { it > 1 } ?: display.heightPixels
        val compact = compactVideo
        val automatic = videoTarget == VideoTarget.Window || compact
        val portrait = (format?.width ?: width) < (format?.height ?: height)
        val short = videoTarget.shortEdge
        val long = short * 16 / 9
        val w = if (automatic) (if (rotated) height else width) else if (portrait) short else long
        val h = if (automatic) (if (rotated) width else height) else if (portrait) long else short
        val par = format?.pixelWidthHeightRatio?.takeIf { it.isFinite() && it > 0f } ?: 1f
        val auto = if (videoPreset == VideoPreset.Auto) adaptiveQuality.decide(
            format?.width ?: 0, format?.height ?: 0, format?.frameRate ?: 0f, format?.averageBitrate ?: 0,
            format?.sampleMimeType, w, h, player.playbackParameters.speed, videoProcessingProtected(),
        ) else null
        return Anime4kUpscale(auto?.preset ?: videoPreset, (w / par).toInt().coerceIn(1, 4096), h.coerceIn(1, 4096),
            !compact && videoTarget == VideoTarget.Source) to (auto?.allowInterpolation ?: true)
    }

    private fun updateVideoEffect() {
        val (effect, allowInterpolation) = if (localUpscale) effectForWindow() else null to true
        val interpolation = if (frameMultiplier > 1) {
            val refreshRate = (outputView ?: view)?.display?.refreshRate ?: 60f
            val limit = if (compactVideo || !allowInterpolation) 0f else refreshRate / player.playbackParameters.speed
            FrameInterpolation(frameMultiplier, limit)
        } else null
        if (effect == appliedEffect && interpolation == appliedInterpolation && sharpen == appliedSharpen) return
        try {
            // Estimate motion at source resolution before reconstructing detail at the target.
            player.setVideoEffects(listOfNotNull(interpolation, effect, VideoSharpen.takeIf { sharpen }))
            appliedEffect = effect
            appliedInterpolation = interpolation
            appliedSharpen = sharpen
        } catch (e: RuntimeException) {
            android.util.Log.w("Playback", "Could not configure video processing", e)
            Toast.makeText(this, R.string.playback_upscale_fallback, Toast.LENGTH_LONG).show()
            skipSavedRoute = true
            if (source != null) selectVideoProcessing(VideoPreset.Native, videoTarget, 1, false) else {
                videoPreset = VideoPreset.Native
                frameMultiplier = 1
                sharpen = false
            }
        }
    }

    internal fun selectVideoProcessing(
        preset: VideoPreset, target: VideoTarget, multiplier: Int = frameMultiplier, sharpen: Boolean = this.sharpen,
    ) {
        if ((preset == videoPreset && target == videoTarget && multiplier == frameMultiplier && sharpen == this.sharpen) ||
            rebuildingPlayback != null || isFinishing || isDestroyed) return
        val selected = source ?: return
        val wasActive = usesVideoEffects
        videoPreset = preset
        videoTarget = target
        frameMultiplier = multiplier
        this.sharpen = sharpen
        adaptiveQuality.reset()
        syncVideoQualitySampling()
        if (usesVideoEffects == wasActive) {
            if (usesVideoEffects) updateVideoEffect()
            updateMenu()
            return
        }
        // Media3 needs effects before the first prepare. A fresh decoder also lets turning
        // this off restore the direct video surface without a GL processing pipeline.
        rebuildingPlayback = playbackSnapshot().apply {
            putBoolean("upscaleRepark", InAppPlayback.mini.value === this@PlaybackActivity)
        }
        decoderRecreation.playback = DecoderPlayback(mediaId, intent.data, playbackAccount, sources, selected,
            subtitle, cloudSubtitle, player.trackSelectionParameters, videoLayer?.snapshot())
        recreate()
    }

    override fun onStart() {
        super.onStart()
        diagnosticsForeground = true
        refreshDiagnostics()
        returnFromMini()
        if (InAppPlayback.mini.value !== this) resumeVisiblePlayback()
        updateDownloadPriority()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Keep the original launch intent and its URI grant for future instance restoration.
        if (!intent.hasExtra(InAppPlayback.EXTRA_RECOVER)) returnFromMini()
    }

    private fun returnFromMini() {
        if (!InAppPlayback.takeExpansion(this)) return
        pullMotion?.reset()
        toggleFullscreen(fullScreenMode, fullscreenOrientation)
    }

    override fun onResume() {
        super.onResume()
        window.decorView.post { applySavedRouting() }
        exitingPip = false
        enteringPip = false
        inPip = isInPictureInPictureMode
        refreshDiagnostics()
        updateChrome()
        launchingAnotherScreen = false
        updatePipParams()
        val host = recoverMiniHost
        if (host != null) {
            recoverMiniHost = null
            minimize(host)
        } else if (InAppPlayback.mini.value === this && !isFinishing) {
            // Reordering a player above Settings, then minimizing there, can leave the parked
            // activity directly underneath Settings. Back should continue to the preceding host.
            val previous = miniHosts.asReversed().drop(1).firstOrNull { name ->
                miniHostInstances[name]?.get()?.isFinishing != true
            }
            openMiniHost(previous ?: ComponentName(this, MainActivity::class.java))
        }
    }

    internal fun resumeVisiblePlayback() {
        setHiddenVideo(false)
        if (::player.isInitialized && resumeOnStart) {
            resumeOnStart = false
            player.play()
        }
        updateDownloadPriority()
    }

    override fun onPause() {
        cancelSeekPreview()
        gestures?.cancelInteraction()
        if (InAppPlayback.mini.value !== this) pullMotion?.reset(true)
        // A quick Back from the mini host can resume this activity before it ever stops.
        openingMiniHost = false
        super.onPause()
    }

    override fun onStop() {
        localVideoTools.cancel()
        diagnosticsForeground = false
        refreshDiagnostics()
        if (::player.isInitialized) {
            savePosition()
            if ((inPip || exitingPip) && !isChangingConfigurations &&
                getSystemService(PowerManager::class.java).isInteractive) {
                // A visible native PiP remains STARTED. Dismissing it must retire the owning
                // activity, otherwise returning to the workspace can resume the dismissed film.
                closePlayback()
            } else if (InAppPlayback.mini.value !== this) pauseHiddenPlayback()
        }
        super.onStop()
        if (::player.isInitialized) updateDownloadPriority()
    }

    internal fun pauseHiddenPlayback() {
        if (!::player.isInitialized) return
        if (backgroundAudioActive()) {
            playbackLoop.stop()
            setHiddenVideo(true)
            return
        }
        resumeOnStart = wantsPlayback
        player.pause()
    }

    internal fun closePlayback() {
        if (isFinishing || isDestroyed) return
        playbackLoop.stop()
        localVideoTools.cancel()
        episodeJob?.cancel()
        stopBackgroundAudio(pause = false)
        stopDownloadPriority()
        readScope?.cancel()
        InAppPlayback.unpark(this)
        if (::player.isInitialized) {
            savePosition()
            resumeOnStart = false
            player.pause()
        }
        finish()
    }

    internal fun rememberMiniHost(host: MiniPlayerHostActivity) {
        val name = host.componentName
        val index = miniHosts.indexOf(name)
        if (index < 0) miniHosts.add(name)
        else miniHosts.subList(index + 1, miniHosts.size).clear()
        miniHostInstances[name] = WeakReference(host)
        openingMiniHost = false
    }

    private fun minimizeFromGesture() {
        if (controlsLocked) return
        gestures?.resetZoom()
        view?.let(frameHandoff::capture)
        miniOrigin = pullMotion?.origin()
        minimize()
    }

    private fun minimize(host: ComponentName = miniHosts.lastOrNull() ?: ComponentName(this, MainActivity::class.java)) {
        if (audio || inPip || isFinishing || InAppPlayback.mini.value === this) return
        launchingAnotherScreen = true
        updatePipParams()
        InAppPlayback.park(this)
        updateChrome()
        openMiniHost(host)
    }

    private fun openMiniHost(host: ComponentName) {
        if (openingMiniHost) return
        openingMiniHost = true
        val destination = if (host.className == LibraryDetailActivity::class.java.name && !LibraryDetailActivity.hasActiveRoute()) {
            ComponentName(this, MainActivity::class.java)
        } else host
        startMiniTransition(Intent().setComponent(destination))
    }

    override fun onAppLocked() {
        playbackLoop.stop()
        localVideoTools.cancel()
        stopBackgroundAudio(pause = true)
        progressEndpoint?.revoke()
        rebindProgressAfterLock = handsetProgress != null
    }

    override fun onDestroy() {
        playbackLoop.stop()
        localVideoTools.cancel()
        progressEndpoint?.revoke()
        playbackHandler.removeCallbacks(sampleVideoQuality)
        stopBackgroundAudio(pause = false)
        scheduleEpisodeSkipping(false)
        skipMessage?.dismiss()
        cancelSeekPreview()
        timeBar = null
        stopDownloadPriority()
        if (observingNetwork) connectivity?.unregisterNetworkCallback(connectivityEvents)
        observingNetwork = false
        sourceRevision++
        readScope?.cancel()
        diagnostics?.showDiagnostics(false, false)
        diagnostics = null
        InAppPlayback.unpark(this)
        outputView?.removeCallbacks(refreshVideoEffect)
        videoOutput(null)
        secondSubtitleJob?.cancel()
        secondSubtitle = null
        videoLayer?.attachTo(null)
        frameHandoff.clear()
        pullMotion?.reset()
        gestures?.dispose()
        view?.player = null
        episodeJob?.cancel()
        watchTimer?.cancel()
        watchSession?.retire()
        session?.release()
        if (::player.isInitialized) {
            sourceListener?.let(player::removeListener)
            player.release()
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // One UI overflow menus and selection dialogs take window focus from their anchor.
        updateControllerTimeout(hasFocus)
    }

    private fun updateControllerTimeout(hasFocus: Boolean = hasWindowFocus()) {
        val surface = view ?: return
        val timeout = if (audio || transportPopupOpen || !hasFocus) 0 else VIDEO_CONTROLS_TIMEOUT_MS
        if (surface.controllerShowTimeoutMs != timeout) surface.controllerShowTimeoutMs = timeout
    }

    @RequiresApi(31)
    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= 35 && pipState.isTransitioningToPip) {
            enteringPip = true
            updateChrome()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode && privateMode) {
            closePlayback()
            return
        }
        scheduleVideoEffect()
        refreshDiagnostics()
        enteringPip = false
        exitingPip = !isInPictureInPictureMode && inPip && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        inPip = isInPictureInPictureMode
        if (!inPip && !isFinishing && ::playerRoot.isInitialized) {
            toggleFullscreen(fullScreenMode, fullscreenOrientation)
        }
        updateChrome()
        if (!systemVideoOnly && ::player.isInitialized && !player.playWhenReady && playerError == null) {
            view?.showController()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && canAutoPip()) enterPip()
    }

    override fun finish() {
        episodeJob?.cancel()
        stopBackgroundAudio(pause = false)
        launchingAnotherScreen = true
        updatePipParams()
        super.finish()
    }

    private fun load(next: PlaybackSource, position: Long = playbackPosition(), autoPlay: Boolean = wantsPlayback) {
        val oldRefresh = refreshJob
        refreshJob = null
        refreshing = false
        oldRefresh?.cancel()
        attemptedSources.clear()
        refreshedLinks = false
        prepare(next, position, autoPlay)
    }

    private fun prepare(
        next: PlaybackSource, position: Long, autoPlay: Boolean,
        reason: PlaybackMilestone = if (source == null) PlaybackMilestone.Open else PlaybackMilestone.Source,
    ) {
        cancelSeekPreview()
        gestures?.cancelInteraction()
        playbackLoop.sourceChanged()
        localVideoTools.cancel()
        sourceListener?.let(player::removeListener)
        watchTimer?.cancel()
        val revision = ++sourceRevision
        adaptiveQuality.reset()
        playbackHandler.removeCallbacks(sampleVideoQuality)
        qualitySample = null
        readScope?.cancel()
        readScope = null
        sourceReady = false
        networkFailure = null
        networkMetrics.source(revision, next.uri, reason, openedAt)
        openedAt = null
        appliedEffect?.lastRenderedFrame = null
        appliedInterpolation?.cadence = null
        preparedPosition = position.coerceAtLeast(0L)
        attemptedSources.add(next.uri)
        if (source != null && source != next) { routeOnNewSource = true; skipSavedRoute = false }
        source = next
        playerError = null
        val item = MediaItem.Builder()
            .setMediaId(mediaId)
            .setTag(revision)
            .setUri(next.uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(if (privateMode) getString(R.string.audio_background) else mediaName).build())
            .setSubtitleConfigurations(listOfNotNull(subtitle))
            .build()
        if (next.uri.scheme == "https" || subtitle != null) {
            val network = next.uri.scheme == "https"
            if (network) observeNetwork()
            val progressive = network && Util.inferContentType(next.uri) == C.CONTENT_TYPE_OTHER
            val upstream = if (progressive) {
                val reads = PlaybackReadScope()
                readScope = reads
                DefaultDataSource.Factory(this, DataSource.Factory {
                    PlaybackHttpSource(reads) { revision == sourceRevision }
                })
            } else DefaultDataSource.Factory(this)
            val cacheOwner = queueSession?.access?.owner ?: playbackAccountSession?.account?.dataScope ?: playbackAccount
            val key = if (progressive) PlaybackCacheMedia.from(cacheOwner, mediaId, next, cacheVersion) else null
            val factory = if (key != null) {
                (application as DroidApplication).playbackDisk.source(key, next.uri, upstream) {
                    if (revision == sourceRevision) networkMetrics.noteCacheRead()
                }
            } else upstream
            val textFactory = subtitle?.uri?.let { caption ->
                transcodedSubtitleFactory(factory, caption, subtitleOptions.encoding, subtitleOptions.language.resolved(this))
            } ?: factory
            val media = DefaultMediaSourceFactory(textFactory).setLoadErrorHandlingPolicy(PlaybackRetryPolicy)
                .createMediaSource(item)
            player.setMediaSource(media, preparedPosition)
        } else player.setMediaItem(item, preparedPosition)
        installSourceListener(sourceRevision, episodeGeneration.value)
        updateDurationVisibility()
        val canPlay = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || isInPictureInPictureMode ||
            InAppPlayback.hostIsVisible(this)
        resumeOnStart = autoPlay && !canPlay
        player.playWhenReady = autoPlay && canPlay
        player.prepare()
        updateDownloadPriority()
    }

    private fun observeNetwork() {
        if (observingNetwork) return
        observingNetwork = runCatching {
            val service = connectivity ?: return
            defaultNetwork = service.activeNetwork
            service.registerDefaultNetworkCallback(connectivityEvents)
        }.isSuccess
    }

    private fun playbackIsVisible() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
        isInPictureInPictureMode || InAppPlayback.hostIsVisible(this)

    private fun hasRecoveryBuffer(): Boolean {
        val duration = player.duration
        val remaining = if (duration > 0) (duration - player.currentPosition).coerceAtLeast(0L) else 6_000L
        return player.totalBufferedDuration + 250 >= minOf(6_000L, remaining)
    }

    private fun holdDownloads(enabled: Boolean): Boolean {
        queueSession?.yieldDownloads?.let { command ->
            if (!enabled || queueSession?.let(::isQueueOwner) == true) return command(enabled)
            return false
        }
        val model = (application as DroidApplication).activeCloudModel ?: return false
        val stamp = playbackAccountSession ?: return false
        if (!enabled) {
            val previous = prioritySession ?: return false
            prioritySession = null
            return model.setPlaybackTransferYield(previous, false)
        }
        if (model.accountSession() != stamp || !InAppPlayback.isCurrent(this)) return false
        val current = model.transferSession() ?: return false
        if (!model.setPlaybackTransferYield(current, true)) return false
        prioritySession = current
        return true
    }

    private fun updateDownloadPriority() {
        if (!::player.isInitialized) return
        window.decorView.removeCallbacks(checkPlaybackPriority)
        checkPlaybackPriority.run()
    }

    private fun stopDownloadPriority() {
        window.decorView.removeCallbacks(checkPlaybackPriority)
        downloadPriority.clear()
    }

    private fun recoverPlayback(message: String, refreshLinks: Boolean = false, withoutSubtitle: Boolean = false) {
        val revision = sourceRevision
        lifecycleScope.launch {
            // Let Media3 finish dispatching its current source callbacks before replacing it.
            yield()
            if (revision != sourceRevision || refreshing || isFinishing) return@launch
            when {
                withoutSubtitle -> {
                    val current = source ?: return@launch
                    subtitle = null
                    cloudSubtitle = null
                    preferSidecar = false
                    Toast.makeText(this@PlaybackActivity, message, Toast.LENGTH_SHORT).show()
                    prepare(current, playbackPosition(), wantsPlayback)
                }
                refreshLinks && !offlinePlayback && mediaId.isNotBlank() && !refreshedLinks -> refreshPlayback(message)
                else -> tryAnotherSource(message)
            }
        }
    }

    private fun tryAnotherSource(message: String) {
        val next = sources.firstOrNull { it.uri !in attemptedSources }
        if (next == null) {
            playerError = message
            return
        }
        announceQualityFallback(next)
        prepare(next, playbackPosition(), wantsPlayback)
    }

    private fun announceQualityFallback(next: PlaybackSource) {
        Toast.makeText(this, getString(R.string.playback_quality_fallback, next.label), Toast.LENGTH_LONG).show()
    }

    private fun playbackPosition() = if (sourceReady) player.currentPosition else preparedPosition

    private fun bindHandsetProgress(position: Long) {
        progressEndpoint?.revoke()
        progressEndpoint = verifiedPlaybackOwner()?.takeIf { mediaId.isNotBlank() }
            ?.let { PlaybackEndpoint(it, mediaId, position) }
        handsetProgress = progressEndpoint?.handset()
    }

    private fun savePosition() {
        if (appLocked || playbackAccountSession?.let { !(application as DroidApplication).accounts.isCurrent(it) } == true) return
        if (hasPlayed && sourceReady && player.playbackState != Player.STATE_IDLE) {
            val ended = player.playbackState == Player.STATE_ENDED
            if (ended && repeatingAtEnd()) return
            val duration = player.duration.takeIf { it > 0 }
            val position = if (ended && duration != null) duration else player.currentPosition.coerceAtLeast(0)
            if (rebindProgressAfterLock && ownsPlaybackData()) {
                rebindProgressAfterLock = false
                bindHandsetProgress(position)
            }
            val write: (Long) -> Unit = { accepted ->
                val local = offlinePositions
                if (local != null) local.write(mediaId, accepted, ended)
                else {
                    watchSession?.checkpoint(accepted, player.duration, ended)
                    olderCoreScope?.let { watchHistory.saveLegacyPosition(it, mediaId, accepted, player.duration, ended) }
                    if (videoQueue != null) editQueue {
                        if (it.position == accepted && it.duration == duration && it.ended == ended) it
                        else it.copy(position = accepted, duration = duration, ended = ended,
                            progressAt = System.currentTimeMillis())
                    }
                    val app = application as DroidApplication
                    val scope = verifiedPlaybackOwner()
                    if (playbackStorage === app && scope != null &&
                        watchHistory.checkpointDevice(scope, QueueVideo(mediaId, mediaName, null), accepted, duration, ended)) {
                        WorkspaceWidget.refresh(app)
                    }
                }
            }
            val lease = handsetProgress
            if (lease == null && !offlinePlayback) write(position)
            if (lease != null && InAppPlayback.isCurrent(this) && verifiedPlaybackOwner() == lease.owner) {
                progressEndpoint?.checkpoint(lease, position, write)
            }
        }
    }

    private fun secondSubtitleOptions() {
        val expected = episodeGeneration.value
        fun current() = expected == episodeGeneration.value && ownsPlaybackData()
        val choices = mutableListOf(getString(R.string.subtitle_second_import) to {
            if (current()) {
                secondPickerEpisode = expected
                launchingAnotherScreen = true
                updatePipParams()
                try {
                    chooseSecondSubtitle.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    secondPickerEpisode = null
                    launchingAnotherScreen = false
                    updatePipParams()
                }
            }
        })
        choices.add(getString(R.string.subtitle_second_delay, subtitleOptions.secondDelayMs) to {
            val entry = androidx.appcompat.widget.AppCompatEditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(subtitleOptions.secondDelayMs.toString())
                selectAll()
            }
            AlertDialog.Builder(this).setTitle(R.string.subtitle_second_delay_title).setView(entry)
                .setPositiveButton(R.string.ui_save) { _, _ ->
                    val offset = entry.text.toString().toIntOrNull()?.takeIf { it in -10_000..10_000 }
                    if (offset != null && current()) {
                        saveSubtitleOptions(subtitleOptions.copy(secondDelayMs = offset))
                        secondSubtitle?.refresh()
                    }
                }.setNegativeButton(R.string.ui_cancel, null).show()
        })
        if (activeSecondUri != null || subtitleOptions.secondUri != null) choices.add(getString(R.string.subtitle_second_remove) to {
            if (current()) {
                secondSubtitleJob?.cancel()
                secondSubtitle?.track = null
                activeSecondUri = null
                activeSecondName = null
                saveSubtitleOptions(subtitleOptions.copy(secondUri = null, secondName = null, secondDelayMs = 0))
            }
        })
        val dialog = AlertDialog.Builder(this).setTitle(R.string.subtitle_second)
            .setItems(choices.map { it.first }.toTypedArray()) { _, index -> if (current()) choices[index].second() }
            .setNegativeButton(R.string.ui_cancel, null).create()
        dialog.show()
    }

    private fun restoreSecondSubtitle() {
        val uri = subtitleOptions.secondUri?.let(Uri::parse)?.takeIf { it.scheme == "content" && hasSubtitleGrant(it) }
        val name = subtitleOptions.secondName
        if (uri != null && name != null) loadSecondSubtitle(uri, name, remember = false)
    }

    internal fun loadSecondSubtitle(uri: Uri, name: String, remember: Boolean) {
        secondSubtitleJob?.cancel()
        val episode = episodeGeneration.value
        val options = subtitleOptions
        secondSubtitleJob = lifecycleScope.launch {
            try {
                val track = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { readSecondSubtitle(it, name, options) }
                } ?: error("No caption document")
                if (episode != episodeGeneration.value || !ownsPlaybackData() || uri == subtitle?.uri) return@launch
                if (remember) {
                    val persisted = runCatching {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }.isSuccess || hasSubtitleGrant(uri)
                    saveSubtitleOptions(subtitleOptions.copy(secondUri = uri.toString().takeIf { persisted },
                        secondName = name.takeIf { persisted }))
                }
                activeSecondUri = uri
                activeSecondName = name
                secondSubtitle?.track = track
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (episode == episodeGeneration.value && ownsPlaybackData() && remember) {
                    Toast.makeText(this@PlaybackActivity, R.string.subtitle_second_unsupported, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun importSubtitle(uri: Uri) {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
        val mime = subtitleMime(name)
        if (mime == null) {
            Toast.makeText(this, getString(R.string.ui_subtitle_file_types), Toast.LENGTH_SHORT).show()
            return
        }
        subtitleJob?.cancel()
        val persisted = runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess || hasSubtitleGrant(uri)
        saveSubtitleOptions(subtitleOptions.selecting(SubtitleChoice.Local, uri.toString().takeIf { persisted }, name))
        setSubtitle(uri, name, mime, null, activate = true)
    }

    private fun attachCloudSubtitle(caption: CloudSubtitle, activate: Boolean = true, remember: Boolean = true) {
        if (offlinePlayback) return
        val mime = subtitleMime(caption.name) ?: return
        subtitleJob?.cancel()
        fetchingSubtitle = true
        val episode = episodeGeneration.value
        val linked = queueSession
        val owner = intent.getStringExtra("watchOwner")
        val device = intent.getStringExtra("watchDeviceScope")
        subtitleJob = lifecycleScope.launch {
            try {
                val response = linked?.refreshLinks(caption.id, owner, device) ?: withContext(Dispatchers.IO) {
                    subtitleRequest("links", "id" to caption.id) as JSONObject
                }
                val uri = httpsUri(response.stringOrNull("download"))
                if (episode != episodeGeneration.value || !subtitleAccountIsCurrent()) return@launch
                if (uri == null) Toast.makeText(this@PlaybackActivity, R.string.ui_subtitle_unavailable, Toast.LENGTH_SHORT).show()
                else {
                    if (remember) saveSubtitleOptions(subtitleOptions.selecting(SubtitleChoice.Cloud, caption.id, caption.name))
                    setSubtitle(uri, caption.name, mime, caption, activate)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (episode == episodeGeneration.value && subtitleAccountIsCurrent()) {
                    Toast.makeText(this@PlaybackActivity, R.string.ui_load_subtitle_failed, Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (subtitleJob === coroutineContext[Job]) fetchingSubtitle = false
            }
        }
    }

    private fun subtitleAccountIsCurrent(): Boolean =
        !isFinishing && !appLocked && queueSession?.isCurrent() != false &&
            playbackAccountSession?.let { (application as DroidApplication).accounts.isCurrent(it) } != false

    private fun subtitleIdentity(): Pair<String, String>? {
        val owner = queueSession?.access?.owner ?: playbackAccountSession?.account?.dataScope ?: playbackAccount
        if (mediaId.isNotEmpty()) return owner?.takeIf(String::isNotBlank)?.let { it to mediaId }
        val local = intent.data?.takeIf { it.scheme in setOf("content", "android.resource") } ?: return null
        return (owner?.takeIf(String::isNotBlank) ?: "device-local") to local.toString()
    }

    private fun readSubtitleOptions() {
        subtitleOptions = subtitleIdentity()?.let { (owner, id) ->
            if (offlinePlayback) subtitleMemory.readOrNull(owner, "offline:$id")
                ?: subtitleMemory.read(owner, id).let {
                    if (it.choice == SubtitleChoice.Cloud) it.selecting(SubtitleChoice.Automatic) else it
                }
            else subtitleMemory.read(owner, id)
        } ?: SubtitleOptions()
        subtitleDelayMs = subtitleOptions.delayMs
    }

    private fun saveSubtitleOptions(options: SubtitleOptions) {
        subtitleOptions = options
        subtitleDelayMs = options.delayMs
        if (subtitleAccountIsCurrent()) subtitleIdentity()?.let { (owner, id) ->
            subtitleMemory.write(owner, if (offlinePlayback) "offline:$id" else id, options)
        }
    }

    internal fun applyCaptionAppearance(surface: PlayerView) = applySubtitleStyle(surface, subtitleOptions)

    private fun configureSubtitleTracks(reset: Boolean) {
        val parameters = player.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguages(*subtitleOptions.language.tags(this).toTypedArray())
        if (reset) {
            parameters.clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitleOptions.choice == SubtitleChoice.Off)
        } else if (subtitleOptions.choice == SubtitleChoice.Off) {
            parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        }
        player.trackSelectionParameters = parameters.build()
    }

    private fun hasSubtitleGrant(uri: Uri): Boolean =
        contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

    private fun restoreLocalSubtitle() {
        if (subtitle != null || subtitleOptions.choice != SubtitleChoice.Local) return
        val uri = subtitleOptions.item?.let(Uri::parse)?.takeIf { it.scheme == "content" && hasSubtitleGrant(it) } ?: return
        val name = subtitleOptions.label ?: return
        val type = subtitleMime(name) ?: return
        subtitle = sidecarConfig(uri, name, type)
        preferSidecar = true
    }

    private fun restoreCloudSubtitle() {
        if (offlinePlayback || audio || subtitle != null || !subtitleAccountIsCurrent()) return
        val caption = when (subtitleOptions.choice) {
            SubtitleChoice.Automatic -> {
                val index = preferredSubtitleIndex(mediaName, cloudSubtitles.map(CloudSubtitle::name),
                    subtitleOptions.language.resolved(this))
                index?.let(cloudSubtitles::get)
            }
            SubtitleChoice.Cloud -> subtitleOptions.item?.let { id ->
                subtitleOptions.label?.let { name -> CloudSubtitle(id, name) }
            }
            else -> null
        }
        caption?.let { attachCloudSubtitle(it, remember = false) }
    }

    private fun restoreEmbeddedSubtitle(tracks: Tracks) {
        val signature = subtitleOptions.item ?: return
        val matches = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSupported).map { EmbeddedSubtitle(group, it) }
        }.filter { it.signature == signature }
        val choice = matches.singleOrNull() ?: matches.singleOrNull { it.format.id == subtitleOptions.label } ?: return
        val override = TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index)
        if (player.trackSelectionParameters.overrides[choice.group.mediaTrackGroup] != override) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setOverrideForType(override).build()
        }
    }

    private fun subtitleSettings() {
        val token = episodeGeneration.value
        showSubtitleOptions(this, subtitleOptions, current = {
            token == episodeGeneration.value && subtitleAccountIsCurrent()
        }) { next ->
            val previous = subtitleOptions
            saveSubtitleOptions(next)
            view?.let(::applyCaptionAppearance)
            val languageChanged = previous.language != next.language
            if (languageChanged) {
                subtitleJob?.cancel()
                subtitle = null
                cloudSubtitle = null
                preferSidecar = false
                configureSubtitleTracks(reset = true)
            }
            if (languageChanged || previous.delayMs != next.delayMs ||
                previous.encoding != next.encoding && subtitle != null) {
                source?.let { load(it) }
            }
            if (languageChanged) restoreCloudSubtitle()
        }
    }

    private fun sidecarConfig(uri: Uri, name: String, mime: String) =
        MediaItem.SubtitleConfiguration.Builder(uri)
            .setId(SIDECAR_ID).setMimeType(mime).setLabel(name).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()

    private fun setSubtitle(uri: Uri, name: String, mime: String, cloud: CloudSubtitle?, activate: Boolean) {
        cloudSubtitle = cloud
        if (activeSecondUri == uri) {
            secondSubtitle?.track = null
            activeSecondUri = null
            activeSecondName = null
            saveSubtitleOptions(subtitleOptions.copy(secondUri = null, secondName = null))
        }
        subtitle = sidecarConfig(uri, name, mime)
        preferSidecar = activate
        if (activate) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        }
        source?.let { load(it) }
    }

    private fun selectSidecarTrack(tracks: Tracks) {
        // Media3 prefixes format IDs with the source index when merging sidecar and embedded tracks.
        for (group in tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }) {
            val index = (0 until group.length).firstOrNull {
                group.getTrackFormat(it).id?.substringAfterLast(':') == SIDECAR_ID && group.isTrackSupported(it)
            } ?: continue
            val override = TrackSelectionOverride(group.mediaTrackGroup, index)
            if (player.trackSelectionParameters.overrides[group.mediaTrackGroup] != override) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setOverrideForType(override).build()
            }
            return
        }
    }

    private fun refreshPlayback(recoveryMessage: String? = null) {
        if (refreshing) return
        val previous = source ?: return
        val position = playbackPosition()
        if (offlinePlayback || mediaId.isBlank()) {
            load(previous, position, wantsPlayback)
            return
        }
        val revision = sourceRevision
        val fileId = mediaId
        val session = queueSession
        val owner = intent.getStringExtra("watchOwner")
        val deviceScope = intent.getStringExtra("watchDeviceScope")
        val requestedAt = SystemClock.elapsedRealtime()
        refreshedLinks = true
        refreshing = true
        refreshJob = lifecycleScope.launch {
            try {
                val response = session?.refreshLinks(fileId, owner, deviceScope) ?: withContext(Dispatchers.IO) {
                    subtitleRequest("links", "id" to fileId) as JSONObject
                }
                val updated = PlaybackSource.from(response)
                if (revision != sourceRevision) return@launch
                val same = updated.matchingQuality(previous.mediaId, previous.isOriginal, previous.uniqueLabelIn(sources), previous.uri)
                sources = updated
                if (updated.isNotEmpty()) {
                    attemptedSources.clear()
                    val next = same ?: updated.first().also(::announceQualityFallback)
                    openedAt = requestedAt
                    prepare(next, playbackPosition(), wantsPlayback, PlaybackMilestone.Reconnect)
                } else {
                    playerError = getString(R.string.ui_play_link_missing)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (revision != sourceRevision) return@launch
                if (recoveryMessage != null) tryAnotherSource(recoveryMessage)
                else playerError = error.message ?: getString(R.string.ui_refresh_play_link_failed)
            } finally {
                if (refreshJob == coroutineContext[Job]) {
                    refreshing = false
                    refreshJob = null
                }
            }
        }
    }

    private fun canAutoPip() = !privateMode && !backgroundAudioActive() && pipSupported && ::player.isInitialized && player.playWhenReady &&
        (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING) &&
        !launchingAnotherScreen && !isFinishing && playerError == null && InAppPlayback.mini.value !== this

    private fun updatePipParams() {
        val surface = view ?: return
        if (!pipSupported || isDestroyed) return
        val sourceView = surface.videoSurfaceView ?: surface
        try {
            setPictureInPictureParams(playbackPipParams(player, sourceView, canAutoPip()))
        } catch (_: IllegalStateException) {
            // Multi-window or device policy can temporarily disallow PiP.
        }
    }

    private fun enterPip() {
        val surface = view ?: return
        if (privateMode || !pipSupported || playerError != null ||
            player.playbackState !in listOf(Player.STATE_READY, Player.STATE_BUFFERING)) return
        view?.hideController()
        try {
            val params = playbackPipParams(player, surface.videoSurfaceView ?: surface, canAutoPip())
            if (!enterPictureInPictureMode(params)) view?.showController()
        } catch (_: IllegalStateException) {
            view?.showController()
            Toast.makeText(this, getString(R.string.ui_picture_in_picture_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleFullscreen(fullscreen: Boolean, orientation: Int = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
        fullScreenMode = fullscreen
        fullscreenBack.isEnabled = fullscreen
        fullscreenOrientation = orientation
        val wanted = if (fullscreen) orientation else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (requestedOrientation != wanted) requestedOrientation = wanted
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
        view?.setFullscreenButtonState(fullscreen)
        updateChrome()
    }

    private fun externalPlayer() {
        val uri = source?.uri ?: return
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        if (uri.scheme == "content") intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            launchingAnotherScreen = true
            updatePipParams()
            startActivity(Intent.createChooser(intent, getString(R.string.ui_choose_player)))
        } catch (_: ActivityNotFoundException) {
            launchingAnotherScreen = false
            updatePipParams()
            Toast.makeText(this, getString(R.string.ui_external_player_missing), Toast.LENGTH_SHORT).show()
        }
    }

    private fun openLocalSubtitles() {
        subtitlePickerEpisode = episodeGeneration.value
        launchingAnotherScreen = true
        updatePipParams()
        try {
            chooseSubtitle.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            launchingAnotherScreen = false
            subtitlePickerEpisode = null
            updatePipParams()
            Toast.makeText(this, R.string.ui_load_subtitle_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPlayer() {
        // Controls drawn over the video use night resources even on a light workspace.
        // Keep the Activity as the base so the display, density and window services stay intact.
        val mediaContext = ContextThemeWrapper(this, R.style.AppTheme).apply {
            applyOverrideConfiguration(Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_YES })
        }
        playerRoot = FrameLayout(mediaContext).apply { setBackgroundColor(Color.BLACK) }
        // Toolbar owns the overflow popup, which uses the same appearance as the other menus.
        playerToolbar = Toolbar(this).apply {
            title = mediaName
            setTitleTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.playback_toolbar_background)
            navigationIcon = context.icon(Symbol.Back, Color.WHITE)
            navigationContentDescription = getString(R.string.ui_back_to_files)
            setNavigationOnClickListener {
                if (fullScreenMode) onBackPressedDispatcher.onBackPressed() else finish()
            }
        }
        val playerSurface = (layoutInflater.cloneInContext(mediaContext)
            .inflate(R.layout.playback_surface, playerRoot, false) as PlayerView).apply {
            if (systemVideoOnly) {
                controllerAutoShow = false
                useController = false
            }
            player = this@PlaybackActivity.player
            controllerShowTimeoutMs = if (audio) 0 else VIDEO_CONTROLS_TIMEOUT_MS
            if (!audio) setFullscreenButtonClickListener { enabled ->
                // Media3 also notifies this listener when we update the button from the mode menu.
                if (enabled != fullScreenMode) toggleFullscreen(enabled)
            }
            findViewById<View>(androidx.media3.ui.R.id.exo_settings).setOnClickListener(::showTransportSettings)
            findViewById<View>(R.id.playback_subtitles).apply {
                showWhen(!audio)
                setOnClickListener {
                    chooseTrack(C.TRACK_TYPE_TEXT, getString(R.string.ui_subtitles), getString(R.string.ui_subtitles_off))
                }
            }
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                controllerVisible = visibility == View.VISIBLE
                updateChrome()
                // A hide deadline can run just before the overflow window acquires focus.
                if (!controllerVisible && !systemVideoOnly && useController &&
                    (playerToolbar.isOverflowMenuShowing || transportPopupOpen)) showController()
            })
        }
        view = playerSurface
        applyCaptionAppearance(playerSurface)
        videoOutput(playerSurface)
        if (!audio) {
            videoLayer = createVideoLayer(this, playerSurface, mediaName, mediaId, playbackAccount, offlinePlayback) { launching ->
                launchingAnotherScreen = launching
                updatePipParams()
            }
            secondSubtitle = SecondSubtitleOverlay(player, { subtitleOptions }) { top, bottom ->
                videoLayer?.reserveCaptions(top, bottom)
            }.also { it.attach(playerSurface) }
            videoLayer?.let { layer ->
                val controls = playerSurface.findViewById<LinearLayout>(R.id.playback_secondary_controls)
                controls.addView(layer.createControl(controls), 0)
            }
            val motion = FullVideoPull(playerRoot, playerSurface, player, { miniCorner }) { frameHandoff.capture(playerSurface) }
            pullMotion = motion
            gestures = PlaybackGestures(playerSurface, motion::pull, {
                motion.cancel()
                frameHandoff.clear()
            }, readBrightness = { window.attributes.screenBrightness },
                setBrightness = { value -> window.attributes = window.attributes.apply { screenBrightness = value } },
                seekBy = ::queueStepSeek, cancelQueuedSeek = ::cancelStepSeek, minimize = ::minimizeFromGesture)
        }
        (playerSurface.videoSurfaceView ?: playerSurface).addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (l != oldL || t != oldT || r != oldR || b != oldB) updatePipParams()
        }
        updateDurationVisibility()
        playerRoot.addView(playerSurface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (!audio) {
            diagnostics = PlaybackDiagnostics(mediaContext, player, ::diagnosticsProcessingStatus).also { panel ->
                playerRoot.addView(panel, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END))
            }
        }
        playerRoot.addView(playerToolbar, FrameLayout.LayoutParams(MATCH_PARENT, dp(56), Gravity.TOP))
        unlockControls = mediaContext.button(getString(R.string.gesture_unlock_controls)) { setControlsLocked(false) }.apply {
            id = R.id.playback_unlock_controls
            visibility = View.GONE
        }
        playerRoot.addView(unlockControls, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
            Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = dp(16) })
        val preview = playerSurface.findViewById<TextView>(R.id.playback_scrub_preview)
        timeBar = playerSurface.findViewById<PlaybackSeekBar>(androidx.media3.ui.R.id.exo_progress).apply {
            showPreview = { position, factor ->
                preview.showWhen(position != null)
                if (position != null) {
                    cancelStepSeek()
                    val clock = elapsedPlaybackTime(position)
                    preview.text = if (factor == 1) clock else getString(R.string.gesture_scrub_precision, clock, factor)
                }
            }
        }
        playerErrorPanel = mediaContext.column().apply {
            setBackgroundResource(R.drawable.playback_transport_background)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            minimumWidth = dp(290)
        }
        playerErrorText = mediaContext.label()
        retryButton = mediaContext.button(getString(R.string.ui_retry_playback)) { refreshPlayback() }
        val externalPlayerButton = mediaContext.button(getString(R.string.ui_external_player), ::externalPlayer)
        val actionGap = resources.getDimensionPixelSize(R.dimen.action_button_spacing)
        playerErrorPanel.addFullWidth(playerErrorText)
        for (button in listOf(retryButton, externalPlayerButton)) {
            playerErrorPanel.addView(button, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = actionGap
            })
        }
        playerRoot.addView(playerErrorPanel, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        val transport = playerSurface.findViewById<LinearLayout>(R.id.playback_transport)
        ViewCompat.setOnApplyWindowInsetsListener(playerRoot) { _, insets ->
            val size = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            playerToolbar.setPadding(size.left, size.top, size.right, 0)
            (playerToolbar.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
                val height = dp(56) + size.top
                if (params.height != height) {
                    params.height = height
                    playerToolbar.layoutParams = params
                }
            }
            val safeControls = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val margin = dp(12)
            diagnostics?.let { panel ->
                val params = panel.layoutParams as FrameLayout.LayoutParams
                val top = dp(62) + safeControls.top
                val left = safeControls.left + margin
                val right = safeControls.right + margin
                if (params.topMargin != top || params.leftMargin != left || params.rightMargin != right) {
                    params.setMargins(left, top, right, 0)
                    panel.layoutParams = params
                }
            }
            val errorMargin = maxOf(safeControls.left, safeControls.right) + margin
            val errorLayout = playerErrorPanel.layoutParams as FrameLayout.LayoutParams
            if (errorLayout.leftMargin != errorMargin || errorLayout.rightMargin != errorMargin) {
                errorLayout.setMargins(errorMargin, 0, errorMargin, 0)
                playerErrorPanel.layoutParams = errorLayout
            }
            val bottom = safeControls.bottom + dp(8)
            val controls = transport.layoutParams as FrameLayout.LayoutParams
            if (controls.leftMargin != safeControls.left + margin ||
                controls.rightMargin != safeControls.right + margin || controls.bottomMargin != bottom
            ) {
                controls.setMargins(safeControls.left + margin, 0, safeControls.right + margin, bottom)
                transport.layoutParams = controls
            }
            insets
        }
        createMenu()
        setContentView(playerRoot)
        updateChrome()
        lifecycleScope.launch {
            state.observe { listOf(sources, source, subtitle, inPip, playerError, refreshing, fetchingSubtitle, videoQueue, switchingEpisode) }
                .collect { updateChrome(); updateMenu() }
        }
    }

    private fun updateDurationVisibility() {
        val surface = view ?: return
        val known = player.duration != C.TIME_UNSET && player.duration >= 0L
        surface.findViewById<TextView>(androidx.media3.ui.R.id.exo_duration).showWhen(known)
        surface.findViewById<TextView>(R.id.playback_unknown_duration).showWhen(!known)
    }

    private fun updateChrome() {
        if (!::playerToolbar.isInitialized || !::playerErrorPanel.isInitialized) return
        val videoOnly = systemVideoOnly
        videoLayer?.view?.showWhen(playerError == null)
        unlockControls.showWhen(controlsLocked && !videoOnly)
        gestures?.update(enabled = !videoOnly && !controlsLocked && playerError == null && InAppPlayback.mini.value !== this,
            controlsVisible = controllerVisible)
        playerToolbar.showWhen(!videoOnly && !controlsLocked &&
            (audio || controllerVisible || playerError != null || playerToolbar.isOverflowMenuShowing))
        view?.let { surface ->
            surface.controllerAutoShow = !videoOnly && !controlsLocked
            val showControls = !videoOnly && !controlsLocked && (playerError == null || transportPopupOpen)
            if (surface.useController != showControls) surface.useController = showControls
            if (videoOnly || controlsLocked) surface.hideController()
            surface.setCustomErrorMessage(if ((refreshing || switchingEpisode) && playerError == null && !videoOnly) getString(R.string.ui_getting_playback_link_ellipsis) else null)
        }
        playerErrorPanel.showWhen(!videoOnly && !controlsLocked && playerError != null)
        playerErrorText.text = playerError
        retryButton.text = if (refreshing) getString(R.string.ui_getting_playback_link) else getString(R.string.ui_retry_playback)
        retryButton.isEnabled = !refreshing
    }

    private fun setControlsLocked(locked: Boolean) {
        if (controlsLocked == locked) return
        controlsLocked = locked
        lockedBack.isEnabled = locked
        cancelSeekPreview()
        gestures?.cancelInteraction()
        updateChrome()
        if (!locked) view?.showController()
    }

    private fun cancelSeekPreview() {
        timeBar?.cancelScrub()
        cancelStepSeek()
    }

    private fun cancelStepSeek() {
        stepTarget = null
        if (::playerRoot.isInitialized) playerRoot.removeCallbacks(applyStepSeek)
    }

    private fun queueStepSeek(offset: Long): Boolean {
        if (controlsLocked || player.duration <= 0L) return false
        val current = stepTarget?.takeIf { stepRevision == sourceRevision } ?: player.currentPosition
        stepRevision = sourceRevision
        stepTarget = (current + offset).coerceIn(0L, player.duration)
        playerRoot.removeCallbacks(applyStepSeek)
        playerRoot.postDelayed(applyStepSeek, 125L)
        return true
    }

    private fun verifiedPlaybackOwner() = playbackAccount?.takeIf {
        !appLocked && it == TransferHistory(playbackStorage).verifiedAccountScope()
    }

    internal fun ownsPlaybackData() = InAppPlayback.isCurrent(this) && !isFinishing && !appLocked &&
        (mediaId.isEmpty() || verifiedPlaybackOwner() != null) &&
        (playbackAccountSession?.let { (application as DroidApplication).accounts.isCurrent(it) } != false)

    private fun readEpisodeWork(parent: String?) {
        val owner = verifiedPlaybackOwner()
        val file = mediaId.takeIf(String::isNotEmpty)?.let { CloudFile(it, mediaName, false, parentId = parent) }
        episodeWork = if (owner != null && file != null) {
            val confirmed = runCatching { ScreenBindings(playbackStorage).read(owner)[file.id] }.getOrNull()
            playbackWork(file, confirmed)
        } else null
        skipRules = episodeWork?.let { episodeSkips.read(checkNotNull(owner), it) } ?: EpisodeSkipRules()
    }

    internal fun applyEpisodeSkipRules(rules: EpisodeSkipRules) {
        skipRules = rules
        scheduleEpisodeSkipping(player.isPlaying)
    }

    private fun scheduleEpisodeSkipping(playing: Boolean) {
        if (!::playerRoot.isInitialized) return
        playerRoot.removeCallbacks(checkSkips)
        if (playing && (playbackLoop.range != null || skipRules.intervals.isNotEmpty())) playerRoot.post(checkSkips)
    }

    private fun ownsMarks() = ownsPlaybackData() && markAccount.currentAccountScope() != null &&
        playbackAccount == markAccount.verifiedAccountScope()

    private fun repeatingAtEnd() = playbackLoop.range?.valid(player.duration) == true &&
        !switchingEpisode && player.playWhenReady && playbackIsVisible() && ownsMarks()

    private fun markOptions() {
        if (!ownsMarks() || audio || !sourceReady) return
        val item = mediaId.takeIf(String::isNotBlank)?.let { "cloud:$it" } ?: intent.data?.let { "local:$it" } ?: return
        val key = PlaybackMarkKey(playbackAccount, item)
        val marks = playbackMarks.read(key)
        val revision = sourceRevision
        fun current() = ownsMarks() && revision == sourceRevision && playbackIsVisible() && !controlsLocked
        fun clock(position: Long) = elapsedPlaybackTime(position)
        fun save(value: PlaybackMarks) {
            playbackMarks.save(key, value)
            markOptions()
        }
        fun setPoint(start: Boolean) {
            val position = player.currentPosition
            val next = if (start) marks.copy(a = position) else marks.copy(b = position)
            if (position !in 0..player.duration || (next.a != null && next.b != null && next.range(player.duration) == null)) {
                Toast.makeText(this, R.string.playback_loop_invalid, Toast.LENGTH_LONG).show()
                return
            }
            playbackLoop.stop()
            save(next)
        }
        val entries = buildList<Pair<String, () -> Unit>> {
            add(getString(R.string.playback_bookmark_add, clock(player.currentPosition)) to {
                if (player.currentPosition in 0..player.duration) save(marks.add(player.currentPosition))
            })
            add(getString(R.string.playback_loop_a, marks.a?.let(::clock) ?: getString(R.string.playback_loop_none)) to { setPoint(true) })
            add(getString(R.string.playback_loop_b, marks.b?.let(::clock) ?: getString(R.string.playback_loop_none)) to { setPoint(false) })
            if (playbackLoop.range != null) add(getString(R.string.playback_loop_off) to { playbackLoop.stop(); markOptions() })
            else marks.range(player.duration)?.let { range ->
                add(getString(R.string.playback_loop_on, clock(range.start), clock(range.end)) to {
                    skipMessage?.dismiss()
                    cancelSeekPreview()
                    playbackLoop.start(range, player.currentPosition)?.let(player::seekTo)
                    scheduleEpisodeSkipping(player.isPlaying)
                })
            }
            if (marks.a != null || marks.b != null) add(getString(R.string.playback_loop_clear) to {
                playbackLoop.stop()
                save(marks.copy(a = null, b = null))
            })
            marks.bookmarks.forEach { point ->
                add(getString(R.string.playback_bookmark_at, clock(point)) to {
                    AlertDialog.Builder(this@PlaybackActivity).setTitle(clock(point))
                        .setPositiveButton(R.string.playback_bookmark_jump) { _, _ ->
                            if (current() && point < player.duration) { cancelSeekPreview(); player.seekTo(point) }
                        }
                        .setNeutralButton(R.string.playback_bookmark_remove) { _, _ ->
                            if (current()) save(marks.copy(bookmarks = marks.bookmarks - point))
                        }.setNegativeButton(R.string.ui_cancel, null).show()
                })
            }
        }
        AlertDialog.Builder(this).setTitle(R.string.playback_marks)
            .setItems(entries.map { it.first }.toTypedArray()) { _, index -> if (current()) entries[index].second() }
            .setNegativeButton(R.string.ui_close, null).show()
    }

    private fun exportVideo() {
        val input = intent.data
        val revision = sourceRevision
        val episode = episodeGeneration.value
        if (input == null || privateMode || !sourceReady || player.currentTracks.groups.any { group ->
                (0 until group.length).any { group.getTrackFormat(it).drmInitData != null }
            }) {
            localVideoTools.unavailable()
            return
        }
        localVideoTools.show(input, player.currentPosition, player.duration) {
            ownsMarks() && !privateMode && revision == sourceRevision && episode == episodeGeneration.value && playbackIsVisible()
        }
    }

    private fun episodeSkipOptions() {
        val owner = verifiedPlaybackOwner()
        val work = episodeWork
        if (owner == null || work == null || !ownsPlaybackData()) {
            Toast.makeText(this, R.string.skip_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val current = episodeGeneration.value
        val fields = listOf(
            R.string.skip_intro_start to skipRules.intro?.start, R.string.skip_intro_end to skipRules.intro?.end,
            R.string.skip_outro_start to skipRules.outro?.start, R.string.skip_outro_end to skipRules.outro?.end,
        ).map { (label, value) ->
            val entry = androidx.appcompat.widget.AppCompatEditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                hint = getString(label)
                setText(value?.div(1000L)?.toString().orEmpty())
            }
            entry
        }
        val form = column().apply {
            setPaddingRelative(dp(20), dp(4), dp(20), 0)
            fields.forEach { addFullWidth(it) }
        }
        fun stillCurrent() = current == episodeGeneration.value && owner == verifiedPlaybackOwner() && ownsPlaybackData()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.skip_title)
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton(R.string.ui_save, null)
            .setNeutralButton(R.string.skip_once) { _, _ -> if (stillCurrent()) skipState.cancel() }
            .setNegativeButton(R.string.ui_cancel, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!stillCurrent()) { dialog.dismiss(); return@setOnClickListener }
                val values = fields.map { it.text.toString().trim() }
                val parsed = runCatching {
                    fun read(index: Int): SkipInterval? {
                        if (values[index].isEmpty() && values[index + 1].isEmpty()) return null
                        val start = values[index].toLong()
                        val end = values[index + 1].toLong()
                        require(start in 0L..86_400L && end in 0L..86_400L)
                        return SkipInterval(start * 1_000, end * 1_000)
                    }
                    EpisodeSkipRules(read(0), read(2))
                }.getOrNull()
                if (parsed == null) {
                    Toast.makeText(this, R.string.skip_invalid, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                episodeSkips.save(owner, work, parsed)
                applyEpisodeSkipRules(parsed)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun backgroundAudioActive() = backgroundAudio != null && BackgroundAudio.current === backgroundAudio &&
        !appLocked && InAppPlayback.isCurrent(this) && !isFinishing &&
        (playbackAccountSession?.let { (application as DroidApplication).accounts.isCurrent(it) } != false)

    private fun setHiddenVideo(hidden: Boolean) {
        if (audio || !::player.isInitialized || audioOnlyHidden == hidden) return
        val parameters = player.trackSelectionParameters
        if (hidden) previousVideoDisabled = C.TRACK_TYPE_VIDEO in parameters.disabledTrackTypes
        audioOnlyHidden = hidden
        player.trackSelectionParameters = parameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, hidden || previousVideoDisabled).build()
    }

    private fun retireBackgroundAtEnd() {
        if (backgroundAudio == null) return
        if (playbackIsVisible()) stopBackgroundAudio(pause = false)
        else playbackHandler.post {
            // The stopped Activity may have no attached decor to dispatch asynchronous cleanup.
            if (backgroundAudio != null && player.playbackState == Player.STATE_ENDED) closePlayback()
        }
    }

    private fun stopBackgroundAudio(pause: Boolean) {
        val lease = backgroundAudio
        backgroundAudio = null
        if (lease != null) BackgroundAudio.release(this, lease)
        if (lease != null && ::player.isInitialized) player.setWakeMode(C.WAKE_MODE_NONE)
        playbackHandler.removeCallbacks(sleep)
        sleepAt = null
        if (pause && ::player.isInitialized) {
            resumeOnStart = false
            episodeJob?.cancel()
            player.pause()
            savePosition()
        }
        if (playbackIsVisible()) setHiddenVideo(false)
        updatePipParams()
    }

    private fun audioControls() {
        if (appLocked || isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val active = backgroundAudioActive()
        val options = buildList {
            add(getString(if (active) R.string.audio_background_off else R.string.audio_background_on) to {
                if (active) stopBackgroundAudio(pause = !playbackIsVisible())
                else {
                    val selected = session
                    if (selected != null && player.playWhenReady &&
                        player.playbackState in setOf(Player.STATE_READY, Player.STATE_BUFFERING)) {
                        val lease = BackgroundAudio.Lease(selected, ::backgroundAudioActive) {
                            if (playbackIsVisible()) stopBackgroundAudio(pause = true) else closePlayback()
                        }
                        backgroundAudio = lease
                        if (BackgroundAudio.start(this@PlaybackActivity, lease)) {
                            player.setWakeMode(C.WAKE_MODE_LOCAL)
                            updatePipParams()
                        } else {
                            backgroundAudio = null
                            Toast.makeText(this@PlaybackActivity, R.string.audio_background_failed, Toast.LENGTH_SHORT).show()
                        }
                    } else Toast.makeText(this@PlaybackActivity, R.string.audio_background_start_playback, Toast.LENGTH_SHORT).show()
                }
            })
            for (minutes in listOf(15, 30, 60)) {
                add(getString(R.string.audio_sleep, minutes) to {
                    playbackHandler.removeCallbacks(sleep)
                    sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L
                    playbackHandler.postDelayed(sleep, minutes * 60_000L)
                    Unit
                })
            }
            if (sleepAt != null) add(getString(R.string.audio_sleep_cancel) to {
                playbackHandler.removeCallbacks(sleep)
                sleepAt = null
            })
        }
        AlertDialog.Builder(this).setTitle(R.string.audio_background)
            .setItems(options.map { it.first }.toTypedArray()) { _, index ->
                if (!appLocked && InAppPlayback.isCurrent(this)) options[index].second()
            }.setNegativeButton(R.string.ui_cancel, null).show()
    }

    private fun createMenu() {
        val toolbar = playerToolbar
        val menu = toolbar.menu
        menu.add(R.string.audio_background).setOnMenuItemClickListener { audioControls(); true }
        if (!audio) {
            menu.add(R.string.skip_title).setOnMenuItemClickListener { episodeSkipOptions(); true }
            menu.add(0, R.id.playback_marks_action, 0, R.string.playback_marks).setOnMenuItemClickListener { markOptions(); true }
            menu.add(0, R.id.playback_export_action, 0, R.string.playback_export).setOnMenuItemClickListener { exportVideo(); true }
        }
        queueAction = menu.add(0, R.id.playback_queue_title, 0, R.string.queue_title).setOnMenuItemClickListener { showQueue(); true }
        previousEpisodeAction = menu.add(0, R.id.playback_queue_previous, 0, R.string.queue_previous).setOnMenuItemClickListener { changeEpisode(-1); true }
        nextEpisodeAction = menu.add(0, R.id.playback_queue_next, 0, R.string.queue_next).setOnMenuItemClickListener { changeEpisode(1); true }
        qualityAction = menu.add(0, R.id.playback_quality, 0, R.string.video_processing_title).apply {
            setIcon(R.drawable.playback_quality_icon)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { chooseQuality(); true }
        }
        cloudSubtitleAction = menu.add(getString(R.string.ui_choose_cloud_subtitles)).apply {
            isVisible = !audio && !offlinePlayback
            setOnMenuItemClickListener { chooseCloudSubtitle(); true }
        }
        if (!audio) {
            menu.add(0, R.id.playback_lock_controls, 0, R.string.gesture_lock_controls).setOnMenuItemClickListener {
                setControlsLocked(true)
                true
            }
            menu.add(0, R.id.playback_reset_zoom, 0, R.string.gesture_reset_zoom).setOnMenuItemClickListener { gestures?.resetZoom(); true }
            menu.add(0, R.id.playback_subtitle_settings, 0, R.string.subtitle_settings).setOnMenuItemClickListener {
                subtitleSettings()
                true
            }
            menu.add(R.string.subtitle_second).setOnMenuItemClickListener { secondSubtitleOptions(); true }
            menu.add(getString(R.string.ui_import_local_subtitles)).setOnMenuItemClickListener {
                openLocalSubtitles(); true
            }
        }
        removeSubtitleAction = menu.add(getString(R.string.ui_remove_external_subtitles)).setOnMenuItemClickListener {
            subtitleJob?.cancel()
            cloudSubtitle = null
            preferSidecar = false
            subtitle = null
            saveSubtitleOptions(subtitleOptions.selecting(SubtitleChoice.Embedded))
            configureSubtitleTracks(reset = true)
            source?.let { load(it) }
            true
        }
        pipAction = menu.add(getString(R.string.ui_picture_in_picture)).apply {
            isVisible = pipSupported && !privateMode
            setOnMenuItemClickListener { enterPip(); true }
        }
        menu.add(getString(R.string.ui_external_player)).setOnMenuItemClickListener { externalPlayer(); true }
        toolbar.overflowIcon = toolbar.overflowIcon?.mutate()?.apply { setTint(Color.WHITE) }
        updateMenu()
    }

    private fun updateMenu() {
        if (!::pipAction.isInitialized) return
        val queue = videoQueue
        queueAction.isVisible = queue != null
        previousEpisodeAction.isVisible = queue != null
        nextEpisodeAction.isVisible = queue != null
        previousEpisodeAction.isEnabled = !switchingEpisode && queue != null && queue.currentIndex > 0
        nextEpisodeAction.isEnabled = !switchingEpisode && queue != null && queue.currentIndex < queue.videos.lastIndex
        qualityAction.isVisible = !audio && sources.isNotEmpty()
        qualityAction.isEnabled = rebuildingPlayback == null && source != null
        val qualityInk = if (usesVideoEffects) playerRoot.context.accentColor()
            else Color.WHITE
        if (qualityAction.iconTintList?.defaultColor != qualityInk) {
            qualityAction.iconTintList = ColorStateList.valueOf(qualityInk)
        }
        val description = source?.label?.let { getString(R.string.ui_current_quality, it) } ?: getString(R.string.ui_quality)
        if (qualityAction.contentDescription != description) {
            qualityAction.contentDescription = description
            qualityAction.tooltipText = description
        }
        removeSubtitleAction.isVisible = !audio && subtitle != null
        if (cloudSubtitleAction.isEnabled == fetchingSubtitle) cloudSubtitleAction.isEnabled = !fetchingSubtitle
        val canEnterPip = playerError == null && player.playbackState == Player.STATE_READY
        if (pipAction.isEnabled != canEnterPip) pipAction.isEnabled = canEnterPip
    }

    private fun qualityInput(option: PlaybackSource): QualityInput {
        val format = if (option == source && sourceReady) player.videoFormat else null
        val width = format?.width?.takeIf { it > 0 } ?: option.width
        val height = format?.height?.takeIf { it > 0 } ?: option.height
        val edge = if (width != null && height != null) minOf(width, height) else null
        val name = option.label.trim().ifEmpty { getString(R.string.ui_other_quality) }
        val resolution = sourceResolutionPattern.find(name)
        val label = when {
            resolution != null -> {
                val compact = resolution.value.filterNot(Char::isWhitespace)
                    .replace('P', 'p').replace('k', 'K').replace('x', '×', ignoreCase = true)
                name.replaceRange(resolution.range, compact)
            }
            height != null -> getString(R.string.playback_source_resolution, name, edge ?: height)
            else -> name
        }
        val dimensions = edge?.let { getString(R.string.playback_source_dimensions, width, height) }
        // Store format preferences without keeping signed URLs or file names.
        val key = edge?.toString() ?: "rendition.${option.mediaId ?: option.sourceLabel}"
        val supportsEnhancement = format == null || Anime4kUpscale.supports(format)
        val supportsInterpolation = supportsEnhancement &&
            (width == null || height == null || FrameInterpolation.supports(width, height))
        return QualityInput(option, label, edge, key, supportsEnhancement, supportsInterpolation, dimensions)
    }

    private fun applySavedRouting() {
        val current = source ?: return
        if (audio || !sourceReady || skipSavedRoute || rebuildingPlayback != null || isFinishing || isDestroyed) return
        val input = qualityInput(current)
        val pending = pendingRoute?.takeIf { it.first == current }
        if (pending != null) { qualitySettings.save(input.key, pending.second); pendingRoute = null }
        val requestedFrames = if (input.supported) qualitySettings.frameMultiplier else 1
        val requestedSharpen = input.supported && qualitySettings.sharpen
        val saved = qualitySettings.target(input.key)
        if (saved == null && !routeOnNewSource) {
            selectVideoProcessing(videoPreset, videoTarget, requestedFrames, requestedSharpen)
            return
        }
        routeOnNewSource = false
        val target = saved?.takeIf { it in VideoTarget.choices(input.edge, saved, input.supported) } ?: VideoTarget.None
        selectVideoProcessing(
            if (target == VideoTarget.None) VideoPreset.Native else qualitySettings.mode, target, requestedFrames, requestedSharpen,
        )
    }

    internal fun renderedEnhancement(): EnhancedFrame? = appliedEffect?.lastRenderedFrame

    private fun enhancementStatus(): String {
        val effect = appliedEffect
        val frame = renderedEnhancement()
        if (frame != null && effect != null) {
            val summary = getString(R.string.video_processing_active, effect.modelName, getString(effect.preset.label),
                frame.input.width, frame.input.height, frame.output.width, frame.output.height)
            return if (frame.input == frame.modelInput && frame.output == frame.modelOutput) summary
            else summary + "\n" + getString(R.string.video_model_resolution, frame.modelInput.width, frame.modelInput.height,
                frame.modelOutput.width, frame.modelOutput.height)
        }
        return getString(when {
            player.videoFormat?.let { !Anime4kUpscale.supports(it) } == true -> R.string.video_processing_unsupported
            localUpscale -> R.string.video_processing_waiting
            appliedSharpen -> R.string.video_sharpen
            else -> R.string.video_choose_target_in_player
        })
    }

    private fun interpolationStatus(input: QualityInput, requested: Int): String {
        val active = input.source == source
        val supported = if (active) qualityInput(input.source).supportsInterpolation else input.supportsInterpolation
        val cadence = appliedInterpolation?.cadence
        return when {
            requested <= 1 -> ""
            !supported || (active && skipSavedRoute) -> getString(R.string.video_frame_unsupported)
            !active || !sourceReady || requested != frameMultiplier -> getString(R.string.video_frame_interpolation_detail)
            compactVideo -> getString(R.string.video_frame_compact)
            appliedInterpolation?.outputLimitHz == 0f -> getString(R.string.video_frame_auto_paused)
            cadence != null && cadence.outputFps > cadence.inputFps ->
                getString(R.string.video_frame_active, cadence.inputFps, cadence.outputFps)
            cadence != null -> getString(R.string.video_frame_at_limit)
            else -> getString(R.string.video_processing_waiting)
        }
    }

    private fun chooseQuality() {
        val episode = episodeGeneration.value
        val active = source ?: return
        val options = sources.toList()
        showQualityRouting(this, options.map(::qualityInput), active, qualitySettings, ::enhancementStatus,
            ::interpolationStatus) { input, target ->
            if (episode != episodeGeneration.value) return@showQualityRouting
            val option = input.source
            val live = sources.matchingQuality(option.mediaId, option.isOriginal, option.uniqueLabelIn(options), option.uri)
            if (live == null) { if (sources.isNotEmpty()) chooseQuality(); return@showQualityRouting }
            skipSavedRoute = false
            pendingRoute = target?.let { live to it }
            if (live != source) load(live) else applySavedRouting()
        }
    }

    private fun chooseCloudSubtitle() {
        if (offlinePlayback) return
        if (cloudSubtitles.isEmpty()) {
            browseSubtitleFolder()
            return
        }
        val episode = episodeGeneration.value
        val choices = cloudSubtitles
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.ui_cloud_subtitles))
            .setItems(subtitleCandidateLabels(this, choices.map(CloudSubtitle::name))) { _, index ->
                if (episode == episodeGeneration.value) attachCloudSubtitle(choices[index])
            }
            .setPositiveButton(R.string.subtitle_browse_drive) { _, _ ->
                if (episode == episodeGeneration.value) browseSubtitleFolder()
            }
            .setNegativeButton(getString(R.string.ui_cancel), null)
            .show()
    }

    private fun browseSubtitleFolder() {
        val episode = episodeGeneration.value
        val history = TransferHistory(playbackStorage)
        val sessionOwner = history.currentAccountScope()
        val cacheOwner = history.verifiedAccountScope()
        val cache = DriveListingCache(playbackStorage)
        showCloudSubtitlePicker(this, subtitleFolderPath,
            readFolder = { parent ->
                val ticket = cache.beginRead()
                val response = subtitleRequest("files", "parent" to parent) as? JSONArray
                    ?: error(getString(R.string.ui_load_failed))
                val files = response.files()
                if (cacheOwner != null) lifecycleScope.launch(Dispatchers.IO) {
                    if (cacheOwner == history.verifiedAccountScope()) cache.write(cacheOwner, parent, files, ticket)
                }
                files
            },
            readCachedFolder = { parent -> cacheOwner?.let { owner ->
                cache.readAfterIndex(owner,parent) ?: runCatching {
                    if (subtitleApi.supportsCachedDriveListing && owner == history.verifiedAccountScope())
                        subtitleApi.cachedDriveListing(parent) else null
                }.getOrNull() ?: cache.read(owner,parent)
            } },
            isCurrentAccount = {
                episode == episodeGeneration.value && sessionOwner != null && sessionOwner == history.currentAccountScope()
            },
            onSelected = { file ->
                if (episode == episodeGeneration.value) attachCloudSubtitle(CloudSubtitle(file.id, file.name))
            },
        )
    }

    private fun subtitleRequest(operation: String, argument: Pair<String, String>): Any? {
        val owner = intent.getStringExtra("watchOwner")
        val deviceScope = intent.getStringExtra("watchDeviceScope")
        return when {
            operation == "links" && owner != null -> subtitleApi.call(operation, argument, "owner" to owner)
            operation == "links" && deviceScope != null ->
                subtitleApi.deviceScopedPlaybackLinks(TransferHistory(playbackStorage), deviceScope, argument.second)
            else -> subtitleApi.call(operation, argument)
        }
    }

    private fun showTransportSettings(anchor: View) {
        PopupMenu(this, anchor, Gravity.END).apply {
            transportPopupOpen = true
            updateControllerTimeout()
            setOnDismissListener {
                transportPopupOpen = false
                updateControllerTimeout()
                updateChrome()
            }
            menu.add(getString(R.string.ui_playback_speed)).setOnMenuItemClickListener {
                val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
                val labels = speeds.map { if (it == 1f) getString(R.string.ui_normal_speed) else "${it}×" }.toTypedArray()
                AlertDialog.Builder(this@PlaybackActivity).setTitle(getString(R.string.ui_playback_speed))
                    .setSingleChoiceItems(labels, speeds.indexOf(player.playbackParameters.speed)) { dialog, index ->
                        player.setPlaybackSpeed(speeds[index])
                        dialog.dismiss()
                    }
                    .setNegativeButton(getString(R.string.ui_cancel), null).show()
                true
            }
            if (player.currentTracks.isTypeSupported(C.TRACK_TYPE_AUDIO)) {
                menu.add(getString(R.string.ui_audio_track)).setOnMenuItemClickListener {
                    chooseTrack(C.TRACK_TYPE_AUDIO, getString(R.string.ui_audio_track), getString(R.string.ui_automatic))
                    true
                }
            }
            if (!audio) {
                menu.add(R.string.playback_fullscreen_portrait).setOnMenuItemClickListener {
                    toggleFullscreen(true, ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT)
                    true
                }
                menu.add(R.string.playback_fullscreen_landscape).setOnMenuItemClickListener {
                    toggleFullscreen(true)
                    true
                }
            }
            show()
        }
    }

    private fun chooseTrack(type: Int, title: String, defaultLabel: String) {
        val episode = episodeGeneration.value
        val options = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSupported).map { group to it }
        }
        if (options.isEmpty() && type != C.TRACK_TYPE_TEXT) return
        val names = DefaultTrackNameProvider(resources)
        val trackNames = options.map { (track, index) -> names.getTrackName(track.getTrackFormat(index)) }
        val counts = trackNames.groupingBy { it }.eachCount()
        val primary = if (type == C.TRACK_TYPE_TEXT) listOf(defaultLabel, getString(R.string.ui_automatic))
            else listOf(defaultLabel)
        val labels = primary + trackNames.mapIndexed { index, name ->
            if (counts.getValue(name) > 1) "$name（${index + 1}）" else name
        }
        val current = player.trackSelectionParameters
        val selectedTrack = options.indexOfFirst { (track, index) ->
            if (type == C.TRACK_TYPE_AUDIO) current.overrides[track.mediaTrackGroup]?.trackIndices?.contains(index) == true
            else type !in current.disabledTrackTypes && track.isTrackSelected(index)
        }
        val selected = if (selectedTrack >= 0) selectedTrack + primary.size
            else if (type == C.TRACK_TYPE_TEXT && C.TRACK_TYPE_TEXT !in current.disabledTrackTypes) 1 else 0
        val dialog = AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, choice ->
                if (episode != episodeGeneration.value) { dialog.dismiss(); return@setSingleChoiceItems }
                val parameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
                    .setTrackTypeDisabled(type, choice == 0 && type == C.TRACK_TYPE_TEXT)
                val option = options.getOrNull(choice - primary.size)
                option?.let { (track, index) ->
                    parameters.setOverrideForType(TrackSelectionOverride(track.mediaTrackGroup, index))
                }
                if (type == C.TRACK_TYPE_TEXT) {
                    subtitleJob?.cancel()
                    preferSidecar = option?.let { (track, index) ->
                        track.getTrackFormat(index).id?.substringAfterLast(':') == SIDECAR_ID
                    } == true
                    val next = when {
                        choice == 0 -> subtitleOptions.selecting(SubtitleChoice.Off)
                        choice == 1 -> subtitleOptions.selecting(SubtitleChoice.Automatic)
                        preferSidecar -> cloudSubtitle?.let { subtitleOptions.selecting(SubtitleChoice.Cloud, it.id, it.name) }
                            ?: subtitle?.let { item ->
                                subtitleOptions.selecting(SubtitleChoice.Local,
                                    item.uri.toString().takeIf { hasSubtitleGrant(item.uri) }, item.label)
                            } ?: subtitleOptions
                        else -> option?.let { (track, index) ->
                            val embedded = EmbeddedSubtitle(track, index)
                            subtitleOptions.selecting(SubtitleChoice.Embedded, embedded.signature, embedded.format.id)
                        } ?: subtitleOptions
                    }
                    saveSubtitleOptions(next)
                }
                player.trackSelectionParameters = parameters.build()
                if (type == C.TRACK_TYPE_TEXT && choice == 1) {
                    if (subtitle != null) {
                        subtitle = null
                        cloudSubtitle = null
                        source?.let { load(it) }
                    }
                    restoreCloudSubtitle()
                }
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.ui_cancel), null)
        if (type == C.TRACK_TYPE_TEXT) {
            if (!offlinePlayback) dialog.setPositiveButton(R.string.ui_choose_cloud_subtitles) { _, _ -> chooseCloudSubtitle() }
            dialog.setNeutralButton(R.string.ui_import_local_subtitles) { _, _ -> openLocalSubtitles() }
        }
        dialog.show()
    }

    companion object {
        private val WATCH_PROCESS = UUID.randomUUID().toString()
        private const val VIDEO_CONTROLS_TIMEOUT_MS = 3_500
        private const val SIDECAR_ID = "pikpak-sidecar"
        private const val CALLING_MINI_HOST = "calling_mini_host"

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
}

internal class PlaybackControlRows(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private lateinit var primaryControls: LinearLayout
    private lateinit var secondaryControls: LinearLayout
    private lateinit var spacer: View

    override fun onFinishInflate() {
        super.onFinishInflate()
        primaryControls = findViewById(R.id.playback_primary_controls)
        secondaryControls = findViewById(R.id.playback_secondary_controls)
        spacer = findViewById(R.id.playback_controls_spacer)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val buttons = primaryControls.children + secondaryControls.children
        val buttonsWidth = buttons.filter { it.visibility != GONE }.sumOf { it.layoutParams.width }
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val stacked = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && availableWidth < buttonsWidth
        val nextOrientation = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != nextOrientation) {
            orientation = nextOrientation
            gravity = if (stacked) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            spacer.showWhen(!stacked)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal class PlaybackTimeline(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private lateinit var clocks: List<TextView>
    private val longestClock = elapsedPlaybackTime(35_999_999_000L) // 9999:59:59

    override fun onFinishInflate() {
        super.onFinishInflate()
        clocks = listOf(
            findViewById(androidx.media3.ui.R.id.exo_position),
            findViewById(androidx.media3.ui.R.id.exo_duration),
            findViewById(R.id.playback_unknown_duration),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        // Leave at least half of a narrow timeline for seeking even at large text sizes.
        val limit = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
            else availableWidth / 4
        // Use font metrics and a multi-day clock, so an episode or source never determines the slot width.
        val width = clocks.maxOf { clock ->
            kotlin.math.ceil(clock.paint.measureText(longestClock)).toInt() + clock.compoundPaddingLeft + clock.compoundPaddingRight
        }.coerceAtMost(limit)
        clocks.forEach { it.layoutParams.width = width }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
