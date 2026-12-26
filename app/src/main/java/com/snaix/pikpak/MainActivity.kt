package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import com.snaix.pikpak.account.LoginView
import com.snaix.pikpak.cloud.containsPikPakShare
import com.snaix.pikpak.drive.Choice
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.player.InAppPlayback
import com.snaix.pikpak.player.MiniPlayerHostActivity
import com.snaix.pikpak.player.PlaybackIntents
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.share.IncomingLinks
import com.snaix.pikpak.transfer.*
import com.snaix.pikpak.ui.PreviewBackCallback
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.update.AUTO_APP_UPDATE_CHECK
import com.snaix.pikpak.update.AUTO_APP_UPDATE_DEFAULT
import com.snaix.pikpak.update.installedAppVersion
import com.snaix.pikpak.workspace.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : MiniPlayerHostActivity() {
    internal val model get() = (application as DroidApplication).cloudModel
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var pendingTransfer: Intent? = null
    private var pendingLauncher: String? = null
    private var pendingWidget: Intent? = null
    private var widgetRequest = 0L
    private var pendingLauncherOwner: String? = null
    private val pickers = WorkspacePickers(this)

    internal fun askTransferNotifications() {
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (android.os.Build.VERSION.SDK_INT < 33 || checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("notifications", MODE_PRIVATE)
        if (prefs.getBoolean("transfer_requested", false)) return
        prefs.edit().putBoolean("transfer_requested", true).apply()
        notificationPermission.launch(permission)
    }

    internal fun askLibraryNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(permission)
        }
    }

    private lateinit var actions: CloudActions
    private lateinit var content: FrameLayout
    private var workspace: WorkspaceView? = null
    private var login: LoginView? = null
    private enum class Stage { Restoring, SignIn, AddAccount, Workspace }
    private var viewStage: Stage? = null
    private val waitingForScreen get() = viewStage == null || viewStage == Stage.Restoring
    private val pendingLinks = ArrayDeque<String>()
    private data class PendingFiles(val files: IncomingFiles.Selection, val owner: String, val restoreId: String?)
    private var pendingFiles: PendingFiles? = null
    private var fileShareRevision = 0L
    private var incomingDialog: AlertDialog? = null
    private var restoredIncomingDialog: Bundle? = null
    private val miniBack = object : PreviewBackCallback({ findViewById(android.R.id.content) }) {
        override fun handleOnBackPressed() {
            restorePreview(animate = false)
            if (InAppPlayback.hasSeparatePip(this@MainActivity) && moveTaskToBack(true)) return
            closeHostedMini()
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private val hash = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) afterAppUnlock {
            model.calculateHash(uri) { value ->
                if (!appLocked) actions.result("PikPak GCID", value, getString(R.string.ui_copy_gcid)) { actions.copy(value, "GCID") }
            }
        }
    }
    private val localVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) afterAppUnlock {
            lifecycleScope.launch {
                val title = withContext(Dispatchers.IO) { queryName(uri) } ?: getString(R.string.ui_local_video)
                afterAppUnlock { startActivity(PlaybackIntents.localIntent(this@MainActivity, uri, title)) }
            }
        }
    }

    private var installingCore = false
    private val installCore = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        lifecycleScope.launch {
            (application as DroidApplication).awaitCore()
            installingCore = false
            if (CoreRuntime.active == null) finish() else model.restoreSession()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Restore picker state before onStart can deliver an Activity Result, even on a cold start.
        installingCore = savedInstanceState?.getBoolean("installingCore") == true
        openWorkspace(savedInstanceState)
        if (!installingCore) lifecycleScope.launch {
            (application as DroidApplication).awaitCore()
            lifecycle.withResumed {
                if (CoreRuntime.active == null && !isFinishing && !installingCore) {
                    installingCore = true
                    installCore.launch(Intent(this@MainActivity, CoreSettingsActivity::class.java))
                }
            }
        }
    }

    private fun openWorkspace(savedInstanceState: Bundle?) {
        pickers.restore(savedInstanceState)
        enableEdgeToEdge()
        pendingTransfer = savedInstanceState?.let { BundleCompat.getParcelable(it, "pendingTransfer", Intent::class.java) }
            ?: intent.takeIf { savedInstanceState == null && it.action == TransferService.DETAIL }
        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList("pendingLinks")?.let(pendingLinks::addAll)
            restoredIncomingDialog = savedInstanceState.getBundle("incomingDialog")
            pendingLauncher = savedInstanceState.getString("pendingLauncher")
            pendingLauncherOwner = savedInstanceState.getString("pendingLauncherOwner")
            pendingWidget = savedInstanceState.getString("pendingWidget")?.let {
                Intent(WorkspaceWidget.ACTION, Uri.parse(it))
            }
            savedInstanceState.getString("incomingOwner")?.let { owner ->
                val uris = savedInstanceState.getStringArrayList("incomingUris")?.map(Uri::parse)
                if (uris.isNullOrEmpty()) model.notice = getString(R.string.upload_share_unavailable)
                else pendingFiles = PendingFiles(IncomingFiles.Selection(uris), owner, savedInstanceState.getString("incomingSelection"))
            }
        }
        content = object : FrameLayout(this) {
            private var externalText = false
            override fun dispatchDragEvent(event: DragEvent): Boolean {
                if (appLocked) return false
                when (event.action) {
                    DragEvent.ACTION_DRAG_STARTED ->
                        externalText = event.localState == null && event.clipDescription?.hasMimeType("text/*") == true
                    // An editable child would otherwise insert a dropped magnet into the search or login field.
                    DragEvent.ACTION_DROP -> if (externalText) {
                        IncomingLinks.fromClip(event.clipData)?.let { return queueLink(it) }
                    }
                    DragEvent.ACTION_DRAG_ENDED -> externalText = false
                }
                val childHandled = super.dispatchDragEvent(event)
                return childHandled || (externalText && event.action != DragEvent.ACTION_DROP)
            }
        }
        setContentView(content)
        // Let the platform launch window cover a short local session restore. Never delay
        // the lock screen or hold the first draw indefinitely on a slow account recovery.
        val deadline = android.os.SystemClock.uptimeMillis() + 350L
        content.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!appLocked && waitingForScreen && model.starting &&
                    android.os.SystemClock.uptimeMillis() < deadline) {
                    content.postInvalidateOnAnimation()
                    return false
                }
                content.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
        onBackPressedDispatcher.addCallback(this, miniBack)
        val freshLauncherEntry = savedInstanceState == null && intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER) && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        afterAppUnlock {
            if (freshLauncherEntry && model.signedIn && !model.starting && !model.addingAccount) {
                model.open(model.startupPage)
            }
            startWorkspace()
        }
        // Reading and publishing shortcuts crosses Binder and can block cold starts.
        lifecycleScope.launch(Dispatchers.IO) { LauncherShortcuts.publish(this@MainActivity) }
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            if (!acceptWidget(intent) && !acceptLauncher(intent)) acceptLinkIntent(intent)
        }
    }

    private val statusOverlay by lazy { WorkspaceStatusOverlay(this) }

    private fun startWorkspace() {
        actions = createActions()
        lifecycleScope.launch {
            var previous = model.accountSession()
            (application as DroidApplication).accounts.current.collect { current ->
                if (previous != null && previous != current) {
                    incomingDialog?.setOnDismissListener(null)
                    incomingDialog?.dismiss()
                    incomingDialog = null
                    pendingLinks.clear()
                    pendingFiles = null
                    fileShareRevision++
                    restoredIncomingDialog = null
                    actions.dismissDialogs()
                    pickers.accountChanged()
                }
                previous = current
            }
        }
        lifecycleScope.launch { InAppPlayback.mini.collect { updateMiniBack() } }
        lifecycleScope.launch {
            model.observe {
                val stage = when {
                    model.renewingSession || model.starting || CoreRuntime.active == null -> Stage.Restoring
                    model.addingAccount -> Stage.AddAccount
                    model.signedIn -> Stage.Workspace
                    else -> Stage.SignIn
                }
                val status = when {
                    stage == Stage.Restoring -> WorkspaceStatus.Restoring
                    stage != Stage.Workspace || model.page != Page.Library -> null
                    model.openingPlayback -> WorkspaceStatus.Opening
                    model.checkingLibraryIndex -> WorkspaceStatus.Index
                    model.checkingSession -> WorkspaceStatus.Checking
                    else -> null
                }
                stage to status
            }.collect { (stage, status) ->
                if (stage != Stage.Restoring || viewStage != Stage.Workspace) showStage(stage)
                statusOverlay.bind(content.getChildAt(0), status)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.observe { model.signedIn to model.page }.collectLatest { (signedIn, page) ->
                    if (signedIn && page == Page.Tasks) model.pollTasks()
                }
            }
        }
        lifecycleScope.launch {
            PreviewWarmupService.indexCommits.collect {
                if (model.page == Page.Library && !appLocked) model.refreshLibraryAfterIndexCommit()
                else model.reloadCachedFolderStats()
            }
        }
        actions.observeNotices { model.location.libraryFileId == null && model.location.libraryBrowse == null }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    privacy.state.collect { state ->
                        if (!state.locked) { if (!model.starting) model.loadDrawerAccount(); model.resumeLibraryCache(); openPendingTransfer(); showPendingLink(); showPendingFiles(); openPendingLauncher(); openPendingWidget() }
                    }
                }
                model.observe { model.signedIn && !model.starting && model.busy == null }.collect { ready ->
                    if (ready) { model.resumeLibraryCache(); openPendingTransfer(); showPendingLink(); showPendingFiles(); openPendingLauncher(); openPendingWidget() }
                }
            }
        }
    }

    override fun onPause() {
        login?.maskPassword()
        super.onPause()
    }

    override fun onStop() {
        workspace?.saveActiveWorkspaceAnchor()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("installingCore", installingCore)
        outState.putParcelable("pendingTransfer", pendingTransfer)
        outState.putString("pendingLauncher", pendingLauncher)
        outState.putString("pendingLauncherOwner", pendingLauncherOwner)
        pendingWidget?.dataString?.takeIf { it.length <= 1024 }?.let { outState.putString("pendingWidget", it) }
        pendingFiles?.let { request ->
            outState.putString("incomingOwner", request.owner)
            outState.putString("incomingSelection", request.restoreId)
            val uris = request.files.uris.map(Uri::toString)
            if (uris.sumOf(String::length) <= 64 * 1024) outState.putStringArrayList("incomingUris", ArrayList(uris))
        }
        pickers.save(outState)
        outState.putStringArrayList("pendingLinks", ArrayList(pendingLinks))
        outState.putBundle("incomingDialog", incomingDialog?.takeIf { it.isShowing }?.onSaveInstanceState() ?: restoredIncomingDialog)
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!::content.isInitialized) return
        updateMiniBack()
        workspace?.openLibraryChildIfNeeded()
        if (!appLocked) (application as DroidApplication).activeCloudModel?.personalDataForeground()
        if (!appLocked && !isInPictureInPictureMode) lifecycleScope.launch {
            val release = (application as DroidApplication).appUpdateChecks.automatic() ?: return@launch
            if (!appLocked && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing &&
                !isInPictureInPictureMode && appearancePreferences().getBoolean(AUTO_APP_UPDATE_CHECK, AUTO_APP_UPDATE_DEFAULT) &&
                release.isNewerThan(installedAppVersion().name)
            ) showDroidUpdate(release)
        }
    }

    private fun updateMiniBack() {
        miniBack.isEnabled = InAppPlayback.ownerForHost(this) != null || InAppPlayback.hasSeparatePip(this)
    }

    internal fun chooseAccount(screen: CloudModel) {
        if (appLocked || screen.busy != null || screen.starting) return
        val active = screen.accountSession()?.account?.id
        val items = screen.accountProfiles.map { profile ->
            val label = profile.email ?: getString(R.string.account_existing)
            Choice(if (profile.id == active) getString(R.string.account_active, label) else label,
                Symbol.Person, selected = profile.id == active) { screen.switchAccount(profile.id) }
        } + Choice(getString(R.string.account_add), Symbol.Plus, separated = true) { screen.beginAccountLogin() }
        actions.choices(getString(R.string.account_switch), items)
    }

    override fun onAppLocked() {
        super.onAppLocked()
        login?.maskPassword()
        fileShareRevision++
        workspace?.cancelPaneDrag()
        // Keep the incoming link queued if the app locks while its dialog is open.
        incomingDialog?.setOnDismissListener(null)
        incomingDialog?.dismiss()
        incomingDialog = null
        restoredIncomingDialog = null
        if (::actions.isInitialized) actions.dismissDialogs()
    }

    override fun onDestroy() {
        if (::actions.isInitialized) actions.dismissDialogs()
        login?.dispose()
        workspace?.dispose()
        incomingDialog?.setOnDismissListener(null)
        incomingDialog?.dismiss()
        super.onDestroy()
    }

    private fun showStage(stage: Stage) {
        if (viewStage == stage) return
        if (viewStage == Stage.Workspace && stage != Stage.Restoring) {
            InAppPlayback.closeCloudPlayback()
            closeHostedMini()
        }
        viewStage = stage
        actions.dismissDialogs()
        workspace?.dispose()
        workspace = null
        login?.dispose()
        login = null
        content.removeAllViews()
        val next = when (stage) {
            Stage.Restoring -> FrameLayout(this).apply {
                addView(android.widget.ImageView(context).apply {
                    setImageResource(applicationInfo.icon)
                }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
            }
            Stage.SignIn, Stage.AddAccount -> {
                // A new account must never inherit an email, password visibility or consent
                // to store a password from the previous sign-in form.
                login = LoginView(this, model, actions, adding = stage == Stage.AddAccount)
                login!!.root
            }
            Stage.Workspace -> {
                workspace = WorkspaceView(this, model, actions)
                workspace!!.host
            }
        }
        content.addView(next)
        content.addView(statusOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (stage == Stage.Workspace) { openPendingTransfer(); showPendingLink(); showPendingFiles() }
        openPendingLauncher()
        openPendingWidget()
    }

    private fun createActions() = CloudActions(this, model).apply {
        pickers.bind(this)
        chooseHash = { hash.launch(arrayOf("*/*")) }
        chooseLocalVideo = { localVideo.launch(arrayOf("video/*")) }
    }

    internal fun queryName(uri: Uri) = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!::content.isInitialized) return
        if (intent.action == TransferService.DETAIL) {
            pendingTransfer = intent
            openPendingTransfer()
        } else if (!acceptWidget(intent) && !acceptLauncher(intent)) acceptLinkIntent(intent)
    }

    private fun acceptWidget(intent: Intent): Boolean {
        if (intent.action != WorkspaceWidget.ACTION) return false
        widgetRequest++
        model.cancelOpening()
        pendingWidget = intent
        openPendingWidget()
        return true
    }

    private fun openPendingWidget() {
        val request = pendingWidget ?: return
        if (appLocked || !::actions.isInitialized || model.starting || model.busy != null || waitingForScreen ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        pendingWidget = null
        val access = model.playbackAccess()
        val privacyEpoch = privacy.accessEpoch
        val generation = widgetRequest
        fun allowed() = generation == widgetRequest && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !appLocked && privacy.accessEpoch == privacyEpoch && model.playbackAccess() == access &&
            !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked && !isFinishing && !isDestroyed
        if (!allowed()) return
        if (viewStage != Stage.Workspace || access == null) return
        fun unavailable() {
            WorkspaceWidget.refresh(this)
            model.notice = getString(R.string.launcher_unavailable)
        }
        val fileId = WorkspaceWidget.resolve(this, request, access, locked = false) ?: return unavailable()
        val profile = access.stamp?.account ?: return
        model.opening(this, {
            withContext(Dispatchers.IO) { WidgetLibrary(application).find(profile, fileId) }
        }) { entry ->
            if (!allowed()) return@opening
            if (entry == null) unavailable()
            else actions.resumeFromWidget(entry) {
                allowed() && WorkspaceWidget.resolve(this@MainActivity, request, access, locked = false) == fileId
            }
        }
    }

    private fun acceptLauncher(intent: Intent): Boolean {
        val id = LauncherShortcuts.read(intent) ?: return false
        pendingLauncher = id
        pendingLauncherOwner = (application as DroidApplication).accounts.current.value?.account?.id
        openPendingLauncher()
        return true
    }

    private fun openPendingLauncher() {
        val id = pendingLauncher ?: return
        if (appLocked || !::actions.isInitialized || model.starting || model.busy != null || waitingForScreen ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val owner = pendingLauncherOwner
        pendingLauncher = null
        pendingLauncherOwner = null
        val stamp = model.accountSession()
        if (!model.signedIn || viewStage != Stage.Workspace || stamp == null || owner != null && owner != stamp.account.id) {
            Toast.makeText(this, R.string.launcher_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        fun allowed() = !appLocked && model.isCurrentAccount(stamp) && !isFinishing && !isDestroyed &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        when (id) {
            LauncherShortcuts.DRIVE -> model.open(Page.Files)
            LauncherShortcuts.RESUME -> actions.resumeFromLauncher(::allowed)
            LauncherShortcuts.DOWNLOAD -> actions.addTask()
            else -> {
                val folder = LauncherShortcuts.verifiedFolder(this, id, stamp)
                if (folder == null) {
                    model.open(Page.Files)
                    model.notice = getString(R.string.launcher_unavailable)
                } else model.openLauncherFolder(folder, ::allowed)
            }
        }
    }

    private fun openPendingTransfer() {
        val request = pendingTransfer ?: return
        if (appLocked || model.starting || !model.signedIn || viewStage != Stage.Workspace ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        pendingTransfer = null
        val owner = request.getStringExtra("owner") ?: return
        val id = request.getStringExtra("task") ?: return
        val tab = TaskTab.entries.find { it.name == request.getStringExtra("tab") } ?: return
        val stamp = model.accountSession() ?: return
        // Only the read-only detail route can survive a process restart. Pause and resume
        // actions must still match the live generation and transfer control revision.
        if (owner != model.transferAccountScope() || (request.getStringExtra(TransferService.ACCOUNT_GENERATION) != stamp.generation &&
            request.getStringExtra(TransferService.DETAIL_SELECTION) != stamp.restoreId)) return
        model.selectTaskTab(tab)
        model.open(Page.Tasks)
        actions.transferDetails(tab, id)
    }

    private fun acceptLinkIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            val files = try { IncomingFiles.parse(intent) } catch (_: RuntimeException) {
                afterAppUnlock { model.notice = getString(R.string.upload_share_unavailable) }
                return
            }
            if (files != null) {
                val session = model.transferSession()
                val owner = session?.accountScope ?: (application as DroidApplication).accounts.selectedScope()
                if (owner == null) {
                    afterAppUnlock { model.notice = getString(R.string.upload_share_account_needed) }
                    return
                }
                pendingFiles = PendingFiles(files, owner, model.accountSession()?.restoreId)
                fileShareRevision++
                afterAppUnlock { showPendingFiles() }
                return
            }
        }
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_VIEW) return
        afterAppUnlock { queueLink(IncomingLinks.fromIntent(intent)) }
    }

    private fun showPendingFiles() {
        val request = pendingFiles ?: return
        if (appLocked || !::actions.isInitialized || model.starting || viewStage != Stage.Workspace || model.busy != null ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val active = model.transferSession()
        if (active == null || request.owner != active.accountScope ||
            request.restoreId != null && model.accountSession()?.restoreId != request.restoreId) {
            pendingFiles = null
            model.notice = getString(R.string.model_account_changed)
            return
        }
        val revision = ++fileShareRevision
        previewIncomingFiles(request.files, active, model, actions,
            latest = { fileShareRevision == revision },
            handled = { if (fileShareRevision == revision) pendingFiles = null })
    }

    private fun queueLink(link: String?): Boolean {
        if (link == null) {
            Toast.makeText(this, getString(R.string.ui_no_shared_url), Toast.LENGTH_SHORT).show()
            return false
        }
        if (link in pendingLinks) return true
        // Keep the activity's saved-state transaction small even if several links arrive while signing in.
        if (link.length + pendingLinks.sumOf { it.length } > 64 * 1024) {
            Toast.makeText(this, getString(R.string.ui_shared_queue_limit), Toast.LENGTH_SHORT).show()
            return false
        }
        pendingLinks.addLast(link)
        showPendingLink()
        return true
    }

    private fun showPendingLink() {
        val link = pendingLinks.firstOrNull() ?: return
        if (appLocked || viewStage != Stage.Workspace || !model.signedIn || model.busy != null || incomingDialog != null ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing || isDestroyed) return
        val dialog = (if (containsPikPakShare(link)) actions.openShare(link) else actions.addTask(initial = link)) ?: return
        incomingDialog = dialog
        restoredIncomingDialog?.let(dialog::onRestoreInstanceState)
        restoredIncomingDialog = null
        dialog.setOnDismissListener {
            incomingDialog = null
            if (model.signedIn) pendingLinks.removeFirstOrNull()
            window.decorView.post { showPendingLink() }
        }
    }
}
