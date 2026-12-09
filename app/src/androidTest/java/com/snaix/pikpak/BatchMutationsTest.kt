package com.snaix.pikpak

import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
import android.widget.ListView
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class BatchMutationsTest {
    @Test fun rulesAndPreviewCatchInvalidNamesCollisionsAndCaseChanges() {
        val first = item("first", "clip-01.mp4")
        val second = item("second", "clip-02.mp4")
        val dotfile = item("dot", ".profile")
        val folder = item("folder", "folder.name", folder = true)
        val taken = item("third", "occupied.mp4")
        val files = listOf(first, second)
        val listings = mapOf("" to files + taken)
        assertEquals(listOf("01-clip.mp4", "02-clip.mp4"),
            RenameOptions(RenameRule.Regex, "(clip)-(\\d+)", "$2-$1", true).names(files))
        assertEquals(listOf("x1.mp4", "x2.mp4"),
            RenameOptions(RenameRule.Number, "x", "1", true).names(files))
        assertEquals(listOf("p.profile-s", "pfolder.name-s"),
            RenameOptions(RenameRule.Affix, "p", "-s", true).names(listOf(dotfile, folder)))
        assertEquals(listOf("field-01.mp4", "field-02.mp4"),
            RenameOptions(RenameRule.Replace, "clip", "field", true).names(files))
        assertEquals(listOf(RenameProblem.Invalid, RenameProblem.Occupied),
            checkRename(files, listOf("bad/name", "Occupied.mp4"), listings).map(RenameRow::problem))
        assertEquals(listOf(RenameProblem.Duplicate, RenameProblem.Duplicate),
            checkRename(files, listOf("Same", "same"), listings).map(RenameRow::problem))
        val swap = checkRename(files, listOf(second.position.name, first.position.name), listings)
        assertTrue(swap.all { it.problem == null })
        val steps = renameSteps(swap, listings, "temp")
        assertEquals(listOf(true, true, false, false), steps.map(BatchStep::temporary))
        assertEquals(listOf("temp-0", "temp-1", "clip-02.mp4", "clip-01.mp4"), steps.map { it.after.name })
        val caseOnly = checkRename(listOf(first), listOf("CLIP-01.mp4"), listings)
        assertEquals(listOf("temp-0", "CLIP-01.mp4"), renameSteps(caseOnly, listings, "temp").map { it.after.name })
    }

    @Test fun interruptedSwapResumesFromDurableStepsAndKeepsOtherAccountHistory() = runBlocking {
        workspace().use { app ->
            val first = item("a", "one")
            val second = item("b", "two")
            val listings = mapOf("" to listOf(first, second))
            val swapped = checkRename(listOf(first, second), listOf("two", "one"), listings)
            val plan = BatchRecord(BatchKind.Rename, renameSteps(swapped, listings, "temp"))
            val remote = RunnerRemote(first, second)
            val journal = MutationJournal(app)
            journal.save("a", plan)
            val paused = DriveMutationRunner(remote, { journal.save("a", it) }).run(plan) { remote.calls == 1 }
            assertEquals(listOf(StepState.Confirmed, StepState.Ready, StepState.Ready, StepState.Ready), paused.steps.map(BatchStep::state))
            assertEquals("temp-0", remote.files.getValue("a").position.name)
            val reopened = MutationJournal(app)
            assertNull(reopened.load("b", plan.id))
            reopened.save("b", plan)
            remote.fail = { call, _, _ -> if (call == 2) throw CloudError("quota", "Rejected before mutation") }
            val rejected = DriveMutationRunner(remote, { reopened.save("a", it) }).run(checkNotNull(reopened.load("a", plan.id)))
            assertEquals(StepState.Retryable, rejected.steps[1].state)
            remote.fail = { _, _, _ -> }
            val result = DriveMutationRunner(remote, { reopened.save("a", it) }).run(checkNotNull(reopened.load("a", plan.id)))
            assertTrue(result.completed)
            assertEquals(5, remote.calls)
            assertEquals(listOf("two", "one"), listOf("a", "b").map { remote.files.getValue(it).position.name })
            assertEquals(plan, reopened.load("b", plan.id))
        }
    }

    @Test fun lostReceiptNeverReplaysWithOnlyTheOriginalStateVisible() = runBlocking {
        workspace().use { app ->
            val a = item("a", "one")
            val b = item("b", "two")
            val plan = BatchRecord(BatchKind.Rename, listOf(
                BatchStep(BatchKind.Rename, a, a.position.copy(name = "first")),
                BatchStep(BatchKind.Rename, b, b.position.copy(name = "second")),
            ))
            val remote = RunnerRemote(a, b)
            val journal = MutationJournal(app)
            remote.fail = { _, step, _ ->
                assertEquals(StepState.Sent, journal.load("a", plan.id)?.steps?.first()?.state)
                assertEquals("a", step.before.id)
                throw CancellationException("Process stopped while request was in flight")
            }
            try {
                DriveMutationRunner(remote, { journal.save("a", it) }).run(plan)
                error("Expected interruption")
            } catch (_: CancellationException) {
                assertEquals(1, remote.calls)
            }
            val reopened = MutationJournal(app)
            val runner = DriveMutationRunner(remote, { reopened.save("a", it) })
            val pending = runner.run(checkNotNull(reopened.load("a", plan.id)))
            assertEquals(StepState.Sent, pending.steps.first().state)
            assertEquals(1, remote.calls)
            remote.files["a"] = a.copy(position = plan.steps.first().after)
            val checked = runner.run(checkNotNull(reopened.load("a", plan.id)), reconcileOnly = true)
            assertEquals(listOf(StepState.Confirmed, StepState.Ready), checked.steps.map(BatchStep::state))
            assertEquals(1, remote.calls)
            remote.fail = { _, step, files ->
                files[step.before.id] = step.before.copy(position = step.after)
                throw CloudError("pending", "The service applied the operation but lost its receipt")
            }
            assertTrue(runner.run(checked).completed)
            assertEquals(2, remote.calls)
        }
    }

    @Test fun reopenedModelUndoesRenameMoveAndTrashAndSkipsPartialConflicts() = runBlocking {
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            var moveRecord: String? = null
            var trashRecord: String? = null
            var renameRecord: String? = null
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    val access = checkNotNull(model.batchAccess())
                    val to = model.reviewFolderTarget("target", emptySet())
                    model.relocateTo(listOf(api.file("movable"), api.file("moved-without-parent")), "move", to, "Move", "Moved")
                    await(model) { model.busy == null }
                    moveRecord = model.mutationHistory().single().id
                    val rename = kotlinx.coroutines.CompletableDeferred<BatchRenamePreview>()
                    model.previewBatchRename(listOf(api.file("renamable"), api.file("external-edit")),
                        RenameOptions(RenameRule.Affix, "New-", "", true)) { rename.complete(it) }
                    val preview = withTimeout(10_000) { rename.await() }
                    await(model) { model.busy == null }
                    model.applyRename(preview)
                    await(model) { model.busy == null }
                    renameRecord = model.mutationHistory().single { it.kind == BatchKind.Rename }.id
                    model.trashWithHistory(listOf(api.file("recoverable"), api.file("permanent")), access)
                    await(model) { model.busy == null }
                    trashRecord = model.mutationHistory().single { it.kind == BatchKind.Trash }.id
                    assertTrue(model.mutationHistory().all(BatchRecord::completed))
                }
                api.changeName("external-edit", "Other device.txt")
                api.removeFixture("lost-parent")
                api.removeFixture("permanent")
                usingModel(app, api, history) { model ->
                    val access = checkNotNull(model.batchAccess())
                    for (id in listOf(moveRecord, renameRecord, trashRecord).map(::checkNotNull)) {
                        model.undoMutation(access, id)
                        await(model) { model.busy == null }
                    }
                    val undo = model.mutationHistory().filter { it.undoOf != null }
                    assertEquals(3, undo.size)
                    assertEquals(setOf(BatchProblem.ParentUnavailable, BatchProblem.Changed, BatchProblem.Unverified),
                        undo.flatMap(BatchRecord::skipped).map(BatchStep::problem).toSet())
                    assertEquals("", api.file("movable").parentId)
                    assertEquals("target", api.file("moved-without-parent").parentId)
                    assertEquals("renamable.txt", api.file("renamable").name)
                    assertEquals("Other device.txt", api.file("external-edit").name)
                    assertEquals(listOf("restore:recoverable"), api.writes.filter { it.startsWith("restore:") })
                    assertFalse(api.inTrash("recoverable"))
                    assertEquals(9, api.writes.size)
                }
            }
        }
    }

    @Test fun keeperIsCheckedAgainBeforeTheNextTrashWrite() = runBlocking {
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            api.onWrite = { op -> if (op == "remove") api.changeName("keeper", "Changed.txt") }
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    model.trashReviewedCopies(checkNotNull(model.batchAccess()), DuplicateKey(FIXTURE_GCID, 42u),
                        listOf("recoverable", "permanent").map(api::reviewed), listOf(api.reviewed("keeper")))
                    await(model) { model.busy == null }
                    val record = model.mutationHistory().single()
                    assertEquals(BatchProblem.RetainedChanged, record.steps.last().problem)
                    assertEquals(listOf("remove:recoverable"), api.writes)
                    assertFalse(api.inTrash("permanent"))
                }
            }
        }
    }

    @Test fun duplicateCleanupRechecksHashPathAndAccountAndCanBeUndone() = runBlocking {
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            val key = DuplicateKey(FIXTURE_GCID, 42u)
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    val access = checkNotNull(model.batchAccess())
                    val copy = api.reviewed("recoverable")
                    val keeper = api.reviewed("keeper")
                    model.trashReviewedCopies(access.copy(owner = "different-account"), key, listOf(copy), listOf(keeper))
                    assertTrue(model.mutationHistory().isEmpty())
                    api.changeHash("recoverable", "B".repeat(40))
                    model.trashReviewedCopies(access, key, listOf(copy), listOf(keeper))
                    await(model) { model.busy == null }
                    assertEquals(BatchProblem.ContentChanged, model.mutationHistory().single().steps.single().problem)
                    api.changeHash("recoverable", FIXTURE_GCID)
                    api.changeParent("recoverable", "target")
                    model.trashReviewedCopies(access, key, listOf(copy), listOf(keeper))
                    await(model) { model.busy == null }
                    assertTrue(api.writes.isEmpty())
                    api.changeParent("recoverable", "")
                    api.changeHash("keeper", null)
                    model.trashReviewedCopies(access, key, listOf(copy), listOf(keeper))
                    await(model) { model.busy == null }
                    assertTrue(api.writes.isEmpty())
                    assertTrue(model.mutationHistory().any { it.steps.single().problem == BatchProblem.RetainedChanged })
                    api.changeHash("keeper", FIXTURE_GCID)
                    model.trashReviewedCopies(access, key, listOf(copy), listOf(keeper))
                    await(model) { model.busy == null }
                    assertTrue(api.inTrash("recoverable"))
                    assertFalse(api.inTrash("keeper"))
                    val done = model.mutationHistory().single(BatchRecord::completed)
                    model.undoMutation(access, done.id)
                    await(model) { model.busy == null }
                    assertFalse(api.inTrash("recoverable"))
                    assertEquals(listOf("remove:recoverable", "restore:recoverable"), api.writes)
                }
            }
        }
    }

    @Test fun pendingTrashCannotServeAsTheOnlyKeeperInANewPlan() = runBlocking {
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            val key = DuplicateKey(FIXTURE_GCID, 42u)
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    val access = checkNotNull(model.batchAccess())
                    val first = api.reviewed("recoverable")
                    val second = api.reviewed("keeper")
                    var attempts = 0
                    api.beforeWrite = {
                        attempts++
                        throw CloudError("pending", "Fixture may still apply the first request")
                    }
                    model.trashReviewedCopies(access, key, listOf(first), listOf(second))
                    await(model) { model.busy == null }
                    assertTrue(model.mutationHistory().single().hasInFlight)
                    api.beforeWrite = { attempts++ }
                    model.trashReviewedCopies(access, key, listOf(second), listOf(first))
                    await(model) { model.busy == null }
                    assertEquals(1, attempts)
                    assertTrue(api.writes.isEmpty())
                }
            }
        }
    }

    @Test fun pausingDuplicateCleanupKeepsUnsentCopiesAndResumesSafely() = runBlocking {
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            val key = DuplicateKey(FIXTURE_GCID, 42u)
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    val access = checkNotNull(model.batchAccess())
                    api.onWrite = { operation ->
                        if (operation == "remove") runBlocking { withContext(Dispatchers.Main) { model.pauseMutation() } }
                    }
                    model.trashReviewedCopies(access, key, listOf("recoverable", "permanent").map(api::reviewed), listOf(api.reviewed("keeper")))
                    await(model) { model.busy == null }
                    val plan = model.mutationHistory().single()
                    assertEquals(listOf(StepState.Confirmed, StepState.Ready), plan.steps.map(BatchStep::state))
                    assertEquals(listOf("remove:recoverable"), api.writes)
                    assertFalse(api.inTrash("permanent"))
                    api.onWrite = {}
                    model.resumeMutation(access, plan.id)
                    await(model) { model.busy == null }
                    assertEquals(listOf("remove:recoverable", "remove:permanent"), api.writes)
                    assertFalse(api.inTrash("keeper"))
                }
            }
        }
    }

    @Test fun movingASelectedFileElsewherePreventsTrashBeforeTheFirstWrite() = runBlocking {
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    val selected = model.entries.single { it.id == "recoverable" }.copy(parentId = null)
                    api.changeParent("recoverable", "target")
                    model.trashWithHistory(listOf(selected), checkNotNull(model.batchAccess()))
                    await(model) { model.busy == null }
                    assertTrue(api.writes.isEmpty())
                    assertTrue(model.mutationHistory().isEmpty())
                    assertEquals(app.getString(R.string.batch_problem_changed), model.notice)
                }
            }
        }
    }

    @Test fun resumeAndUndoSurviveStoppingTheAppProcess() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val phase = arguments.getString("batchRestartPhase")
        assumeTrue(phase == "seed" || phase == "reopen")
        val seed = phase == "seed"
        val runId = UUID.fromString(arguments.getString("batchRestartId")).toString()
        val directory = File(instrument.targetContext.cacheDir, "batch-restart-$runId")
        if (seed) check(directory.mkdir()) else check(directory.isDirectory)
        val app = WorkspaceFixtureApplication(instrument.targetContext, directory)
        val checkpoint = File(directory, "synthetic-service.json")
        var retainedForReopen = false
        try {
            app.appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
            val history = account(app)
            val saved = checkpoint.takeIf { !seed }?.let { JSONObject(it.readText()) }
            if (saved != null) check(saved.getInt("pid") != Process.myPid())
            val api = MutationGateway(saved?.getJSONArray("files")?.objects()?.map(BatchItem::from))
            withContext(Dispatchers.Main) {
                usingModel(app, api, history) { model ->
                    val access = checkNotNull(model.batchAccess())
                    if (seed) {
                        val target = model.reviewFolderTarget("target", emptySet())
                        model.relocateTo(listOf(api.file("movable")), "move", target, "Move", "Moved")
                        await(model) { model.busy == null }
                        model.renameWithHistory(api.file("renamable"), "new.txt", access)
                        await(model) { model.busy == null }
                        model.trashWithHistory(listOf(api.file("recoverable")), access)
                        await(model) { model.busy == null }
                        val plans = model.mutationHistory()
                        assertEquals(setOf(BatchKind.Move, BatchKind.Rename, BatchKind.Trash), plans.map(BatchRecord::kind).toSet())
                        assertTrue(plans.all(BatchRecord::completed))
                        assertEquals(3, api.writes.size)
                        val preview = kotlinx.coroutines.CompletableDeferred<BatchRenamePreview>()
                        model.previewBatchRename(listOf(api.file("keeper"), api.file("permanent")),
                            RenameOptions(RenameRule.Affix, "New-", "", true)) { preview.complete(it) }
                        val draft = withTimeout(10_000) { preview.await() }
                        await(model) { model.busy == null }
                        api.onWrite = { throw CancellationException("Fixture lost the call after service commit") }
                        model.applyRename(draft)
                        await(model) { model.busy == null }
                        val unfinished = model.mutationHistory().single { it.hasInFlight }
                        assertEquals(listOf(StepState.Sent, StepState.Ready), unfinished.steps.map(BatchStep::state))
                        assertEquals(4, api.writes.size)
                    } else {
                        val historyBeforeUndo = model.mutationHistory()
                        assertEquals(4, historyBeforeUndo.size)
                        val unfinished = historyBeforeUndo.single { it.hasInFlight }
                        model.resumeMutation(access, unfinished.id)
                        await(model) { model.busy == null }
                        assertEquals(listOf("rename:permanent"), api.writes)
                        assertTrue(model.mutationHistory().single { it.id == unfinished.id }.completed)
                        historyBeforeUndo.filter(BatchRecord::completed).forEach {
                            model.undoMutation(access, it.id)
                            await(model) { model.busy == null }
                        }
                        assertEquals(3, model.mutationHistory().count { it.undoOf != null && it.completed })
                        assertEquals("", api.file("movable").parentId)
                        assertEquals("renamable.txt", api.file("renamable").name)
                        assertFalse(api.inTrash("recoverable"))
                        assertEquals(4, api.writes.size)
                    }
                }
            }
            if (seed) {
                checkpoint.writeText(JSONObject().put("pid", Process.myPid()).put("files", api.snapshot()).toString())
                retainedForReopen = true
            }
            instrument.sendStatus(0, android.os.Bundle().apply { putString("batchRestartProcess", "$phase:${Process.myPid()}") })
        } finally {
            if (!retainedForReopen) app.close()
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun selectionActionsShowPreviewBeforeWriting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway()
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
                val model = screen.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(app, api, transferHistory = history) }
                    })["batch-mutations-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                }
                fun visibleText() = WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>()
                    .flatMap { it.descendants.toList() }.filterIsInstance<TextView>().filter(View::isShown)
                fun clickSheetRow(activity: MainActivity, label: Int): Boolean {
                    val sheet = activity.supportFragmentManager.findFragmentByTag(CloudActionSheet.TAG) as? CloudActionSheet
                        ?: return false
                    val list = sheet.view?.findViewById<ListView>(R.id.cloud_sheet_actions) ?: return false
                    val position = sheet.actions.indexOfFirst { it.title == activity.getString(label) }
                    if (position < 0) return false
                    val row = list.getChildAt(position - list.firstVisiblePosition)
                    if (row == null) {
                        list.setSelection(position)
                        return false
                    }
                    return list.performItemClick(row, position, list.adapter.getItemId(position))
                }
                fun awaitScreen(label: String, test: (MainActivity) -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 10_000
                    while (SystemClock.elapsedRealtime() < until) {
                        if (screen.onActivity(test)) return
                        SystemClock.sleep(20)
                    }
                    error("Expected $label")
                }
                awaitScreen("fixture ready") { model.signedIn && !model.loading }
                screen.onActivity { activity ->
                    model.select(api.file("renamable"))
                    model.select(api.file("external-edit"))
                    CloudActions(activity, model).selectionMenu()
                }
                awaitScreen("batch rename menu") { activity ->
                    clickSheetRow(activity, R.string.batch_rename)
                }
                awaitScreen("affix rule") { activity ->
                    clickSheetRow(activity, R.string.batch_affix)
                }
                awaitScreen("rule form") { activity ->
                    val field = visibleText().filterIsInstance<TextInputEditText>().firstOrNull() ?: return@awaitScreen false
                    field.setText("Test-")
                    visibleText().firstOrNull { it.id == android.R.id.button1 &&
                        it.text.toString() == activity.getString(R.string.ui_preview) }?.performClick() == true
                }
                awaitScreen("two preview rows without mutation") {
                    assertTrue(api.writes.isEmpty())
                    visibleText().any { "Test-renamable.txt" in it.text } && visibleText().any { "Test-external-edit.txt" in it.text }
                }
                awaitScreen("confirm rename") { activity ->
                    visibleText().firstOrNull { it.id == android.R.id.button1 &&
                        it.text.toString() == activity.getString(R.string.ui_rename) }?.performClick() == true
                }
                awaitScreen("both writes confirmed") { model.busy == null && api.writes.size == 2 }
                assertEquals("Test-renamable.txt", api.file("renamable").name)
            }
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun duplicatePreviewKeepsOneCopyAndShowsPathsBeforeAnyWrite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        workspace().use { app ->
            val history = account(app)
            val api = MutationGateway(duplicatesEnabled = true)
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
                val model = screen.onActivity { activity ->
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(app, api, transferHistory = history) }
                    })["duplicate-preview-fixture", CloudModel::class.java].also { activity.showFixture(it) }
                }
                fun views() = WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>()
                    .flatMap { it.descendants.toList() }.filter(View::isShown)
                fun awaitScreen(label: String, test: (MainActivity) -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 10_000
                    while (SystemClock.elapsedRealtime() < until) {
                        if (screen.onActivity(test)) return
                        SystemClock.sleep(20)
                    }
                    error("Expected $label")
                }
                fun clickButton(activity: MainActivity, label: Int) = views().filterIsInstance<TextView>()
                    .firstOrNull { it.id == android.R.id.button1 && it.text.toString() == activity.getString(label) }
                    ?.performClick() == true
                fun clickRow(contains: String) = views().filterIsInstance<TextView>().firstOrNull { contains in it.text }?.let { row ->
                    val list = generateSequence<View>(row) { it.parent as? View }.filterIsInstance<ListView>().firstOrNull()
                    val position = list?.getPositionForView(row) ?: return@let false
                    position >= 0 && list.performItemClick(row, position, list.adapter.getItemId(position))
                } == true
                awaitScreen("workspace") { model.signedIn && !model.loading }
                screen.onActivity { CloudActions(it, model).duplicates.open() }
                awaitScreen("start scan") { clickButton(it, R.string.duplicate_scan) }
                awaitScreen("exact group") { clickRow(FIXTURE_GCID) }
                awaitScreen("select one") { clickRow("/recoverable.txt") }
                awaitScreen("try selecting the last copy") { clickRow("/keeper.txt") }
                awaitScreen("the last copy stays unchecked") {
                    val list = views().filterIsInstance<ListView>().firstOrNull { it.checkedItemCount > 0 }
                    assertTrue(api.writes.isEmpty())
                    list?.checkedItemCount == 1
                }
                awaitScreen("review selection") { clickButton(it, R.string.ui_preview) }
                awaitScreen("both full paths visible before writing") {
                    val labels = views().filterIsInstance<TextView>().map { it.text.toString() }
                    assertTrue(api.writes.isEmpty())
                    labels.any { "/recoverable.txt" in it } && labels.any { "/keeper.txt" in it }
                }
                awaitScreen("confirm trash") { clickButton(it, R.string.ui_move_to_trash) }
                awaitScreen("only selected copy trashed") { model.busy == null && api.writes == listOf("remove:recoverable") }
                assertFalse(api.inTrash("keeper"))
            }
        }
    }

    private fun workspace() = WorkspaceFixtureApplication(InstrumentationRegistry.getInstrumentation().targetContext).apply {
        appearancePreferences().edit().putBoolean(DRIVE_FOLDER_STATS, false).commit()
    }

    private fun account(app: WorkspaceFixtureApplication) =
        TransferHistory(app).apply { authenticate("mutation-fixture@example.invalid") {} }

    private suspend fun usingModel(app: WorkspaceFixtureApplication, api: Gateway, history: TransferHistory, run: suspend (CloudModel) -> Unit) {
        val model = CloudModel(app, api, transferHistory = history)
        try {
            await(model) { model.signedIn && !model.loading }
            run(model)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    private suspend fun await(model: CloudModel, ready: () -> Boolean) {
        withTimeout(10_000) { model.observe(ready).first { it } }
    }

    private class RunnerRemote(vararg initial: BatchItem) : BatchRemote {
        val files = initial.associateBy(BatchItem::id).toMutableMap()
        var calls = 0
        var fail: (Int, BatchStep, MutableMap<String, BatchItem>) -> Unit = { _, _, _ -> }
        override suspend fun inspect(step: BatchStep) = files[step.before.id]
        override suspend fun validate(step: BatchStep, retained: List<BatchItem>) = null
        override suspend fun submit(step: BatchStep) {
            fail(++calls, step, files)
            files[step.before.id] = files.getValue(step.before.id).copy(position = step.after)
        }
    }

    private class MutationGateway(
        initial: List<BatchItem>? = null,
        duplicatesEnabled: Boolean = false,
    ) : Gateway {
        override val supportsDriveDuplicates = duplicatesEnabled
        val writes = java.util.concurrent.CopyOnWriteArrayList<String>()
        var beforeWrite: () -> Unit = {}
        var onWrite: (String) -> Unit = {}
        private val contentIds = mutableMapOf<String, String?>()
        private val files = (initial ?: listOf(
            item("target", "Target", folder = true), item("lost-parent", "Lost parent", folder = true),
            item("movable", "movable.txt"), item("moved-without-parent", "moved.txt", "lost-parent"),
            item("renamable", "renamable.txt"), item("external-edit", "external-edit.txt"),
            item("recoverable", "recoverable.txt"), item("permanent", "permanent.txt"), item("keeper", "keeper.txt"),
        )).associateBy(BatchItem::id).toMutableMap()

        @Synchronized fun snapshot() = JSONArray(files.values.map(BatchItem::json))

        @Synchronized fun changeHash(id: String, hash: String?) { contentIds[id] = hash }
        @Synchronized fun reviewed(id: String): BatchItem = files.getValue(id).let {
            it.copy(gcid = FIXTURE_GCID, reviewedPath = "/" + it.position.name)
        }
        @Synchronized fun file(id: String) = CloudFile.from(row(files.getValue(id)))
        @Synchronized fun inTrash(id: String) = files.getValue(id).position.inTrash
        @Synchronized fun removeFixture(id: String) { files.remove(id) }
        @Synchronized fun changeParent(id: String, parent: String) {
            val file = files.getValue(id)
            files[id] = file.copy(position = file.position.copy(parent = parent))
        }
        @Synchronized fun changeName(id: String, name: String) {
            val file = files.getValue(id)
            files[id] = file.copy(position = file.position.copy(name = name))
        }

        @Synchronized override fun call(operation: String, vararg args: Pair<String, Any?>): Any? {
            val values = args.toMap()
            return when (operation) {
                "init" -> true
                "files" -> JSONArray(files.values.filter { !it.position.inTrash && it.position.parent == values["parent"] }.map(::row))
                "info" -> row(files[values["id"]] ?: throw CloudError("request", "Missing fixture item"))
                "trash" -> JSONArray(files.values.filter { it.position.inTrash }.map(::row))
                "drive_duplicate_scan" -> JSONObject().put("snapshot", "fixture").put("candidates", 2).put("remaining", 0)
                "drive_duplicate_page" -> {
                    val key = values["group"] as? JSONObject
                    val group = DuplicateKey(FIXTURE_GCID, 42u).json().put("count", 2)
                    val members = listOf("recoverable", "keeper").map { id ->
                        val item = reviewed(id)
                        JSONObject().put("id", id).put("name", item.position.name).put("path", item.reviewedPath)
                            .put("parent", item.position.parent).put("size", "42").put("modified", item.revision.modified)
                            .put("gcid", FIXTURE_GCID)
                    }
                    JSONObject().put("groups", JSONArray(if (key == null) listOf(group) else emptyList()))
                        .put("total", if (key == null) 1 else 2)
                        .put("files", JSONArray(if (key == null) emptyList() else members))
                }
                "rename", "move", "remove", "restore" -> {
                    beforeWrite()
                    val id = if (operation == "rename") values["id"] as String else (values["ids"] as List<*>).single() as String
                    val file = files.getValue(id)
                    val target = when (operation) {
                        "rename" -> file.position.copy(name = values["name"] as String)
                        "move" -> file.position.copy(parent = values["parent"] as String)
                        "remove" -> file.position.copy(inTrash = true)
                        else -> file.position.copy(inTrash = false)
                    }
                    check(files.values.none { it.id != id && it.position.parent == target.parent &&
                        it.position.inTrash == target.inTrash && renameKey(it.position.name) == renameKey(target.name) })
                    files[id] = file.copy(position = target)
                    writes += "$operation:$id"
                    onWrite(operation)
                    null
                }
                else -> JSONArray()
            }
        }

        private fun row(item: BatchItem) = JSONObject().put("id", item.id).put("name", item.position.name)
            .put("parent_id", item.position.parent).put("kind", if (item.folder) "Folder" else "File")
            .put("size", item.revision.size).put("modified_time", item.revision.modified)
            .put("hash", contentIds.getOrDefault(item.id, FIXTURE_GCID))
    }

    private companion object {
        val FIXTURE_GCID = "A".repeat(40)
        fun item(id: String, name: String, parent: String = "", folder: Boolean = false) =
            BatchItem(id, folder, BatchPosition(parent, name), BatchRevision("42", "2026-01-01T00:00:00Z"))
    }
}
