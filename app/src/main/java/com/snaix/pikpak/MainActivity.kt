package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.autofill.AutofillManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.app.AlertDialog
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.oneuiproject.oneui.layout.ToolbarLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : MiniPlayerHostActivity() {
    @androidx.annotation.VisibleForTesting
    internal var fixtureCloudModel: CloudModel? = null
    internal val model get() = fixtureCloudModel ?: (application as DroidApplication).cloudModel
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var pendingTransfer: Intent? = null
    private var pendingLauncher: String? = null
    private var pendingWidget: Intent? = null
    private var widgetRequest = 0L
    private var pendingLauncherOwner: String? = null
    private var pickerGeneration: String? = null
    private var resourcePickerAccess: PlaybackAccess? = null
    private data class ZipSelection(val zip: LocalZip, val paths: Set<String>, val name: String, val access: PlaybackAccess)
    private var zipSelection: ZipSelection? = null

    private val torrentResource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val access = resourcePickerAccess.also { resourcePickerAccess = null }
        if (uri != null && access != null) afterAppUnlock {
            if (model.playbackAccess() == access) actions.resourcePreviews.torrent(uri, access)
        }
    }
    private val zipResource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val access = resourcePickerAccess.also { resourcePickerAccess = null }
        if (uri != null && access != null) afterAppUnlock {
            if (model.playbackAccess() == access) actions.resourcePreviews.localZip(uri, queryName(uri), access) { zip, paths, name ->
                zipSelection?.zip?.close()
                zipSelection = ZipSelection(zip, paths, name, access)
                try {
                    zipTarget.launch(null)
                } catch (_: RuntimeException) {
                    zipSelection = null
                    zip.close()
                    model.notice = getString(R.string.ui_picker_failed)
                }
            }
        }
    }
    private val zipTarget = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val selection = zipSelection ?: return@registerForActivityResult
        if (uri == null) {
            zipSelection = null
            selection.zip.close()
        } else afterAppUnlock {
            if (zipSelection === selection) {
                zipSelection = null
                if (model.playbackAccess() == selection.access) {
                    actions.resourcePreviews.extractZip(selection.zip, selection.paths, selection.name, uri, selection.access)
                } else selection.zip.close()
            }
        }
    }

    internal fun askTransferNotifications() {
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (android.os.Build.VERSION.SDK_INT < 33 || checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("notifications", MODE_PRIVATE)
        if (prefs.getBoolean("transfer_requested", false)) return
        prefs.edit().putBoolean("transfer_requested", true).apply()
        notificationPermission.launch(permission)
    }

    internal fun askLibraryNotifications() {
        if (fixtureMode || fixtureCloudModel != null || android.os.Build.VERSION.SDK_INT < 33) return
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(permission)
        }
    }

    private lateinit var actions: CloudActions
    private lateinit var content: FrameLayout
    private lateinit var transferPicker: TransferPickerState
    private var workspace: WorkspaceView? = null
    private var login: LoginView? = null
    private var fixtureMode = false
    private var viewStage = -1
    private val pendingLinks = ArrayDeque<String>()
    private data class PendingFiles(val files: IncomingFiles.Selection, val owner: String, val session: TransferSession?)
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

    private val upload = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = transferPicker.takeUpload()
        val generation = takePickerGeneration()
        if (uris.isNotEmpty()) completeTransferPicker(generation) {
            askTransferNotifications()
            model.finishTransferPicker(target) { model.upload(uris, it) }
        }
    }
    private val uploadTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val target = transferPicker.takeUpload()
        val generation = takePickerGeneration()
        if (uri != null) completeTransferPicker(generation) {
            askTransferNotifications()
            model.finishTransferPicker(target) { model.uploadTree(uri, it) }
        }
    }
    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val selection = transferPicker.takeDownloadSelection()
        val generation = takePickerGeneration()
        if (uri != null) completeTransferPicker(generation) {
            model.finishTransferPicker(selection?.files?.singleOrNull()) {
                confirmDownload(listOf(it), uri, tree = false, selection?.accountScope)
            }
        }
    }
    private val saveTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val selection = transferPicker.takeDownloadSelection()
        val generation = takePickerGeneration()
        if (uri != null) completeTransferPicker(generation) {
            model.finishTransferPicker(selection?.takeIf { it.files.isNotEmpty() }) {
                confirmDownload(it.files, uri, tree = true, it.accountScope)
            }
        }
    }
    private val restoreDownloadAccess = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val key = transferPicker.takeDownloadAccess()
        val generation = takePickerGeneration()
        if (uri != null) completeTransferPicker(generation) {
            model.finishTransferPicker(key) { selected ->
                model.transferSession()?.let { model.restoreTransferAccess(selected, uri, it) }
            }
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
                afterAppUnlock { startActivity(PlaybackActivity.localIntent(this@MainActivity, uri, title)) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        transferPicker = TransferPickerState(cacheDir, savedInstanceState)
        pickerGeneration = savedInstanceState?.getString("pickerGeneration")
        enableEdgeToEdge()
        pendingTransfer = savedInstanceState?.getParcelable("pendingTransfer")
            ?: intent.takeIf { savedInstanceState == null && it.action == TransferService.DETAIL }
        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList("pendingLinks")?.let(pendingLinks::addAll)
            restoredIncomingDialog = savedInstanceState.getBundle("incomingDialog")
            pendingLauncher = savedInstanceState.getString("pendingLauncher")
            pendingLauncherOwner = savedInstanceState.getString("pendingLauncherOwner")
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
                if (!appLocked && viewStage <= 0 && model.starting &&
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
            if (freshLauncherEntry && !fixtureMode && model.signedIn && !model.starting && !model.addingAccount) {
                model.open(model.startupPage)
            }
            startWorkspace()
        }
        if (fixtureCloudModel == null) LauncherShortcuts.publish(this)
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            if (!acceptWidget(intent) && !acceptLauncher(intent)) acceptLinkIntent(intent)
        }
    }

    private var recoveryOverlay: FrameLayout? = null

    @androidx.annotation.VisibleForTesting
    internal fun showRecovery(failed: Boolean) {
        recoveryOverlay?.let(content::removeView)
        if (failed && workspace?.hasContentForRecovery() != true) {
            recoveryOverlay = null
            model.openRequiredSignIn()
            showStage(1)
            return
        }
        val overlay = FrameLayout(this).apply {
            // The retained workspace is read-only until a fresh account stamp is available.
            isClickable = true
            val badge = CornerStatusBadge(context).apply { failed(failed) }
            val target = FrameLayout(context).apply {
                contentDescription = getString(if (failed) R.string.session_sign_in_action else R.string.session_restoring)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                addView(badge, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                if (failed) {
                    isFocusable = true
                    tooltipText = contentDescription
                    setOnClickListener { if (!appLocked) model.openRequiredSignIn() }
                }
            }
            addView(target, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.TOP))
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val safe = insets.getInsets(libraryDetailSafeInsets)
                view.setPadding(safe.left + dp(8), safe.top + dp(4), safe.right + dp(8), safe.bottom)
                insets
            }
        }
        content.getChildAt(0)?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        content.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        recoveryOverlay = overlay
        overlay.requestApplyInsets()
    }

    private fun startWorkspace() {
        actions = productionActions()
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
                    resourcePickerAccess = null
                    zipSelection?.zip?.close()
                    zipSelection = null
                }
                previous = current
            }
        }
        lifecycleScope.launch { InAppPlayback.mini.collect { updateMiniBack() } }
        lifecycleScope.launch {
            model.observe {
                when {
                    model.signInRequired -> -2
                    model.renewingSession -> -1
                    model.starting -> 0
                    model.signedIn && !model.addingAccount -> 2
                    else -> 1
                }
            }.collect { stage ->
                if (fixtureMode) return@collect
                recoveryOverlay?.let(content::removeView)
                recoveryOverlay = null
                content.getChildAt(0)?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                when {
                    stage == -2 -> showRecovery(failed = true)
                    stage <= 0 -> {
                        if (viewStage != 2) showStage(0)
                        showRecovery(failed = false)
                    }
                    else -> showStage(stage)
                }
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
                if (!fixtureMode) {
                    if (model.page == Page.Library && !appLocked) model.refreshLibraryAfterIndexCommit()
                    else model.reloadCachedFolderStats()
                }
            }
        }
        lifecycleScope.launch {
            model.observe { model.notice.takeIf { model.location.libraryFileId == null && model.location.libraryBrowse == null } }.collect { message ->
                if (message != null) {
                    if (!appLocked) actions.showNotice(message)
                    model.notice = null
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    privacy.state.collect { state ->
                        if (!state.locked) { model.resumeLibraryCache(); openPendingTransfer(); showPendingLink(); showPendingFiles(); openPendingLauncher(); openPendingWidget() }
                    }
                }
                model.observe { model.signedIn && !model.starting && model.busy == null }.collect { ready ->
                    if (ready) { model.resumeLibraryCache(); openPendingTransfer(); showPendingLink(); showPendingFiles(); openPendingLauncher(); openPendingWidget() }
                }
            }
        }
    }

    override fun onStop() {
        workspace?.saveActiveWorkspaceAnchor()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("pendingTransfer", pendingTransfer)
        outState.putString("pendingLauncher", pendingLauncher)
        outState.putString("pendingLauncherOwner", pendingLauncherOwner)
        outState.putString("pickerGeneration", pickerGeneration)
        transferPicker.saveInstanceState(outState)
        outState.putStringArrayList("pendingLinks", ArrayList(pendingLinks))
        outState.putBundle("incomingDialog", incomingDialog?.takeIf { it.isShowing }?.onSaveInstanceState() ?: restoredIncomingDialog)
    }

    override fun onPostResume() {
        super.onPostResume()
        updateMiniBack()
        workspace?.openLibraryChildIfNeeded()
        if (!appLocked && !fixtureMode && fixtureCloudModel == null && !isInPictureInPictureMode) lifecycleScope.launch {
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
        workspace?.dispose()
        incomingDialog?.setOnDismissListener(null)
        incomingDialog?.dismiss()
        if (isFinishing) transferPicker.clear()
        zipSelection?.zip?.close()
        zipSelection = null
        super.onDestroy()
    }

    private fun showStage(stage: Int, screenModel: CloudModel = model, screenActions: CloudActions = actions) {
        if (viewStage == stage) return
        if (viewStage == 2 && stage == 1) {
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
            0 -> FrameLayout(this).apply {
                addView(android.widget.ImageView(context).apply {
                    setImageResource(applicationInfo.icon)
                }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
            }
            1 -> {
                login = LoginView(this, screenModel, screenActions)
                login!!.root
            }
            else -> {
                workspace = WorkspaceView(this, screenModel, screenActions)
                workspace!!.host
            }
        }
        content.addView(next)
        if (!fixtureMode) {
            if (stage == 2) { openPendingTransfer(); showPendingLink(); showPendingFiles() }
            openPendingLauncher()
            openPendingWidget()
        }
    }

    internal fun showFixture(fixture: CloudModel, signedIn: Boolean = true) {
        fixtureMode = true
        viewStage = -1
        showStage(if (signedIn) 2 else 1, fixture, CloudActions(this, fixture))
    }

    private fun productionActions() = CloudActions(this, model).apply {
        chooseUpload = { folder -> launchTransferPicker {
            transferPicker.saveUpload(folder)
            upload.launch(arrayOf("*/*"))
        } }
        chooseUploadTree = { folder -> launchTransferPicker {
            transferPicker.saveUpload(folder)
            uploadTree.launch(null)
        } }
        chooseSave = { file -> launchTransferPicker {
            transferPicker.saveDownload(listOf(file), model.transferAccountScope())
            save.launch(safeFileName(file.name))
        } }
        chooseTree = { files -> launchTransferPicker {
            transferPicker.saveDownload(files, model.transferAccountScope())
            saveTree.launch(null)
        } }
        chooseTransferAccess = { key -> launchTransferPicker {
            transferPicker.saveDownloadAccess(key)
            restoreDownloadAccess.launch(null)
        } }
        chooseHash = { hash.launch(arrayOf("*/*")) }
        chooseLocalVideo = { localVideo.launch(arrayOf("video/*")) }
        chooseTorrent = { openResourcePicker(torrentResource, arrayOf("application/x-bittorrent", "application/octet-stream")) }
        chooseLocalZip = { openResourcePicker(zipResource, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
    }

    private fun openResourcePicker(picker: androidx.activity.result.ActivityResultLauncher<Array<String>>, types: Array<String>) {
        if (appLocked) return
        resourcePickerAccess = model.playbackAccess() ?: return
        try {
            picker.launch(types)
        } catch (_: RuntimeException) {
            resourcePickerAccess = null
            model.notice = getString(R.string.ui_picker_failed)
        }
    }

    private fun confirmDownload(files: List<CloudFile>, uri: Uri, tree: Boolean, account: String?) {
        val session = model.transferSession()
        if (session == null || session.accountScope != account) {
            model.notice = getString(R.string.model_account_changed)
            return
        }
        lifecycleScope.launch {
            val plan = model.previewDownloadSpace(files, uri, tree)
            if (appLocked || model.transferSession() != session || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            fun line(label: Int, value: Long?) = getString(label) + " · " +
                (value?.let(::readableBytes) ?: getString(R.string.transfer_space_unknown))
            val summary = listOfNotNull(
                line(R.string.transfer_stage_free, plan.staging?.free),
                if (plan.sharedVolume) getString(R.string.transfer_target_shared) else line(R.string.transfer_target_free, plan.target?.free),
                line(R.string.transfer_stage_peak, plan.stagingPeak),
                line(R.string.transfer_target_needed, plan.targetBytes),
                line(R.string.transfer_shared_peak, plan.sharedPeak).takeIf { plan.sharedVolume },
                getString(R.string.transfer_folder_estimate).takeIf { files.any(CloudFile::folder) },
                getString(R.string.transfer_space_exhausted).takeIf { plan.insufficient },
            ).joinToString("\n")
            val dialog = AlertDialog.Builder(this@MainActivity).setTitle(R.string.ui_download_to_device)
                .setMessage(summary).setNegativeButton(R.string.ui_cancel, null)
            if (!plan.insufficient) dialog.setPositiveButton(R.string.ui_start_download) { _, _ ->
                if (!appLocked && model.transferSession() == session) {
                    askTransferNotifications()
                    model.exportPicked(files, uri, tree, account)
                }
            }
            actions.show(dialog.create())
        }
    }

    private fun launchTransferPicker(launch: () -> Unit) {
        if (appLocked) return
        pickerGeneration = model.accountSession()?.generation
        try {
            launch()
        } catch (_: Exception) {
            transferPicker.clear()
            pickerGeneration = null
            model.notice = getString(R.string.ui_picker_failed)
        }
    }

    private fun takePickerGeneration(): String? = pickerGeneration.also { pickerGeneration = null }

    private fun completeTransferPicker(generation: String?, action: () -> Unit) = afterAppUnlock {
        if (generation != null && generation == model.accountSession()?.generation) action()
        else model.notice = getString(R.string.model_account_changed)
    }

    private fun queryName(uri: Uri) = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == TransferService.DETAIL) {
            pendingTransfer = intent
            openPendingTransfer()
        } else if (!acceptWidget(intent) && !acceptLauncher(intent)) acceptLinkIntent(intent)
    }

    private fun acceptWidget(intent: Intent): Boolean {
        if (intent.action != WorkspaceWidget.ACTION) return false
        widgetRequest++
        pendingWidget = intent
        openPendingWidget()
        return true
    }

    private fun openPendingWidget() {
        val request = pendingWidget ?: return
        if (appLocked || !::actions.isInitialized || model.starting || model.busy != null || viewStage <= 0 ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        pendingWidget = null
        val access = model.playbackAccess()
        val privacyEpoch = privacy.accessEpoch
        val generation = widgetRequest
        fun allowed() = generation == widgetRequest && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !appLocked && privacy.accessEpoch == privacyEpoch && model.playbackAccess() == access &&
            !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked && !isFinishing && !isDestroyed
        if (!allowed()) return
        if (viewStage != 2 || access == null) return
        val fileId = WorkspaceWidget.resolve(this, request, access, locked = false) ?: return
        val profile = access.stamp?.account ?: return
        lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) {
                runCatching { WidgetLibrary(application).find(profile, fileId) }.getOrNull()
            }
            if (!allowed() || model.busy != null) return@launch
            if (entry == null) WorkspaceWidget.refresh(this@MainActivity)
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
        if (appLocked || !::actions.isInitialized || model.starting || model.busy != null || viewStage <= 0 ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val owner = pendingLauncherOwner
        pendingLauncher = null
        pendingLauncherOwner = null
        val stamp = model.accountSession()
        if (!model.signedIn || viewStage != 2 || stamp == null || owner != null && owner != stamp.account.id) {
            Toast.makeText(this, R.string.launcher_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        fun allowed() = !appLocked && model.isCurrentAccount(stamp) && !isFinishing && !isDestroyed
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
        if (appLocked || model.starting || !model.signedIn || viewStage != 2) return
        pendingTransfer = null
        val owner = request.getStringExtra("owner") ?: return
        val id = request.getStringExtra("task") ?: return
        val tab = TaskTab.entries.find { it.name == request.getStringExtra("tab") } ?: return
        if (owner != model.transferAccountScope() ||
            request.getStringExtra(TransferService.ACCOUNT_GENERATION) != model.accountSession()?.generation) return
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
                pendingFiles = PendingFiles(files, owner, session)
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
        if (appLocked || !::actions.isInitialized || model.starting || viewStage != 2 || model.busy != null ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        pendingFiles = null
        val active = model.transferSession()
        if (active == null || request.owner != active.accountScope || (request.session != null && active != request.session)) {
            model.notice = getString(R.string.model_account_changed)
            return
        }
        val revision = fileShareRevision
        previewIncomingFiles(request.files, active, model, actions) { fileShareRevision == revision }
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
        if (appLocked || viewStage != 2 || !model.signedIn || model.busy != null || incomingDialog != null ||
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

private class LoginView(
    activity: MainActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    val root = ToolbarLayout(activity).apply {
        setTitle(activity.getString(R.string.app_name))
        showNavigationButton = false
        isExpandable = true
        setExpanded(true, false)
    }
    private val content = activity.column().apply { setPadding(activity.dp(24), activity.dp(16), activity.dp(24), activity.dp(22)) }
    private val message = activity.label("", 14f).apply {
        setTextColor(activity.themeColor(com.google.android.material.R.attr.colorError))
        setLines(2)
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.INVISIBLE
        setOnClickListener {
            AlertDialog.Builder(activity).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
        }
    }
    private val email = field(activity, activity.getString(R.string.ui_email), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val password = field(activity, activity.getString(R.string.ui_password), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, password = true)
    private val remember = AppCompatCheckBox(activity).apply {
        text = activity.getString(R.string.ui_remember_sign_in)
    }
    private val signIn = activity.button(activity.getString(R.string.ui_sign_in)) {
        val emailValue = email.editText?.text?.toString().orEmpty()
        val passwordValue = password.editText?.text?.toString().orEmpty()
        if (emailValue.isNotBlank() && passwordValue.isNotEmpty()) {
            WindowCompat.getInsetsController(activity.window, content).hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            model.login(emailValue, passwordValue, remember.isChecked) {
                runCatching { activity.getSystemService(AutofillManager::class.java)?.commit() }
                password.editText?.text?.clear()
            }
        } else {
            showMessage(activity.getString(R.string.ui_missing_credentials))
        }
    }.apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val verification = activity.button(activity.getString(R.string.ui_verify_in_browser)) { model.challenge?.let(actions::openVerification) }
    private val retrySession = activity.button(activity.getString(R.string.ui_retry_session), model::restoreSession)
    private val manualLogin = activity.button(activity.getString(R.string.ui_sign_in_password), model::useLoginForm)
    private val job: Job

    init {
        val heading = activity.label("", 16f).apply {
            setPadding(0, 0, 0, activity.dp(17))
        }
        content.addFullWidth(heading)
        val accounts = activity.button(activity.getString(R.string.account_switch)) { activity.chooseAccount(model) }
        val cancelAccount = activity.button(activity.getString(R.string.ui_cancel), model::cancelAccountLogin)
        listOf(email, password, remember, message, retrySession, manualLogin, signIn,
            accounts, cancelAccount).forEach { view ->
            content.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = activity.dp(10) })
        }
        val utility = activity.row()
        utility.addView(activity.button(activity.getString(R.string.ui_local_gcid)) { actions.chooseHash() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        utility.addView(activity.button(activity.getString(R.string.ui_appearance), actions::theme),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = activity.resources.getDimensionPixelSize(R.dimen.action_button_spacing)
            })
        content.addFullWidth(utility)
        // A browser challenge is appended so it does not move the form's existing actions.
        verification.visibility = View.GONE
        content.addView(verification, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = activity.dp(10)
        })
        root.addView(ScrollView(activity).apply { addView(content) }, ToolbarLayout.ToolbarLayoutParams(MATCH_PARENT, MATCH_PARENT))
        job = activity.lifecycleScope.launch {
            model.observe { LoginState(model.busy, model.authError, model.challenge, model.canRetrySession,
                model.accountProfiles.isNotEmpty(), model.accountEmail, model.addingAccount, model.signedIn) }.collect {
                (busy, error, challenge, canRetrySession, hasAccounts, accountEmail, adding, signedIn) ->
                accounts.showWhen(hasAccounts)
                accounts.isEnabled = busy == null
                cancelAccount.showWhen(adding && signedIn)
                cancelAccount.isEnabled = busy == null
                if (email.editText?.text.isNullOrBlank() && accountEmail != null && !adding) {
                    email.editText?.setText(accountEmail)
                }
                heading.text = if (canRetrySession) activity.getString(R.string.ui_session_unavailable) else activity.getString(R.string.ui_sign_in_cloud_intro)
                listOf(email, password, remember, signIn).forEach { it.showWhen(!canRetrySession) }
                manualLogin.showWhen(canRetrySession)
                manualLogin.isEnabled = busy == null
                signIn.isEnabled = busy == null
                signIn.text = busy ?: activity.getString(R.string.ui_sign_in)
                email.isEnabled = busy == null
                password.isEnabled = busy == null
                remember.isEnabled = busy == null
                showMessage(error)
                verification.showWhen(challenge != null)
                verification.isEnabled = busy == null
                retrySession.showWhen(canRetrySession)
                retrySession.isEnabled = busy == null
            }
        }
    }

    private fun showMessage(value: String?) {
        message.text = value.orEmpty()
        message.visibility = if (value.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
    }

    private data class LoginState(
        val busy: String?, val error: String?, val challenge: String?, val canRetrySession: Boolean,
        val hasAccounts: Boolean, val accountEmail: String?, val adding: Boolean, val signedIn: Boolean,
    )

    private fun field(activity: MainActivity, title: String, kind: Int, password: Boolean = false) =
        TextInputLayout(activity).apply {
            hint = title
            if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            addView(TextInputEditText(context).apply {
                id = if (password) R.id.login_password else R.id.login_email
                inputType = kind
                isSingleLine = true
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                if (password) setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
                else setAutofillHints(View.AUTOFILL_HINT_USERNAME, View.AUTOFILL_HINT_EMAIL_ADDRESS)
                isSaveEnabled = !password
            })
        }

    fun dispose() { job.cancel() }
}
