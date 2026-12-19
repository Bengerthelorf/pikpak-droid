package com.snaix.pikpak

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.account.AccountProfile
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.drive.preview.MemberSelection
import com.snaix.pikpak.library.*
import com.snaix.pikpak.player.PlaybackIntents
import com.snaix.pikpak.transfer.*
import com.snaix.pikpak.workspace.LibraryRouteState
import com.snaix.pikpak.workspace.Page
import com.snaix.pikpak.workspace.WorkspaceLocation
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class RecoveryTest {
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        UUID.randomUUID().toString()).apply { mkdirs() }
    private val account = AccountSession(AccountProfile("id", null, "a"), "old", "one")
    private val restored = account.copy(generation = "new")
    private val uri = Uri.parse("content://fixture.invalid/download")

    @Test fun selectionAndScrollOnlyReturnForIdenticalDocuments() {
        val draft = MemberSelection()
        draft.bind(byteArrayOf(1, 2), 2_000)
        draft.checked.addAll(listOf(4, 1999))
        draft.levels.add(MemberSelection.Level(1, 52, -9))
        val next = MemberSelection(draft.save())
        next.bind(byteArrayOf(1, 2), 2_000)
        assertEquals(draft.checked, next.checked)
        assertEquals(draft.levels, next.levels)
        next.bind(byteArrayOf(1, 3), 2_000)
        assertTrue(next.checked.isEmpty())
        assertEquals(listOf(MemberSelection.Level(-1)), next.levels)
    }

    @After fun cleanUp() { directory.deleteRecursively() }

    private fun recreate(draft: TransferPickerState): TransferPickerState {
        val state = Bundle()
        draft.saveInstanceState(state)
        assertEquals(1, state.size())
        return checkNotNull(TransferPickerState.restore(directory, state))
    }

    @Test fun pickerWaitsForAcknowledgement() {
        val draft = TransferPickerState.create(directory)
        val target = Folder("", "Files")
        draft.save(account, PickerKind.Upload, target)
        val next = recreate(draft)
        assertFalse(next.returned)
        next.receive(PickerKind.Upload, listOf(uri))
        val pending = recreate(next)
        assertTrue(pending.returned)
        assertThrows(TransferOwnerChanged::class.java) { pending.read(restored.copy(restoreId = "other")) }
        assertThrows(TransferOwnerChanged::class.java) { pending.read(restored.copy(account = account.account.copy(dataScope = "b"))) }
        assertEquals(target, pending.read(restored).target)
        assertEquals(listOf(uri), pending.read(restored).uris)
        pending.clear()
        assertFalse(next.returned)
        assertEquals(0, directory.listFiles()?.size)
    }

    @Test fun newlyPreparedPickerCanBeLaunchedOnlyForItsOwner() {
        val draft = TransferPickerState.create(directory)
        val file = CloudFile("test", "One UI.zip", false, 100)
        draft.save(account, PickerKind.Save, files = listOf(file))
        val next = recreate(draft)
        val launch = next.launchFor(restored)
        assertEquals(PickerKind.Save, launch.kind)
        assertEquals(file, launch.file)
        assertThrows(TransferOwnerChanged::class.java) { next.launchFor(account.copy(restoreId = "other")) }
        next.clear()
        assertThrows(IllegalStateException::class.java) { next.launchFor(account) }
    }

    @Test fun pickerCleansAbandonedDraftsWithoutDroppingARecentResult() {
        val abandoned = TransferPickerState.create(directory)
        val recent = TransferPickerState.create(directory)
        for (draft in listOf(abandoned, recent)) draft.save(account, PickerKind.Archive)
        directory.listFiles()!!.forEach { assertTrue(it.setLastModified(1000)) }
        recent.receive(PickerKind.Archive, listOf(uri))
        val unrelated = File(directory, "transfer-picker-notes.json").apply {
            writeText("preserve")
            setLastModified(1000)
        }
        TransferPickerState.prune(directory)
        assertThrows(IllegalStateException::class.java) { abandoned.launchFor(account) }
        assertEquals(listOf(uri), recent.read(account).uris)
        assertEquals("preserve", unrelated.readText())
    }

    @Test fun largeSelectionAndMismatchedResult() {
        val draft = TransferPickerState.create(directory)
        val files = List(3000) { CloudFile(it.toString(), "Directory " + it, true) }
        draft.save(account, PickerKind.SaveTree, files = files)
        draft.receive(PickerKind.Save, listOf(uri))
        assertThrows(IllegalArgumentException::class.java) { draft.read(restored) }
        draft.receive(PickerKind.SaveTree, listOf(uri))
        assertEquals(files.map { it.id }, recreate(draft).read(restored).files.map { it.id })
    }

    @Test fun restoreArchiveAfterRecreation() {
        val bytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use {
                it.putNextEntry(ZipEntry("one.txt"))
                it.write("contents".toByteArray())
                it.closeEntry()
            }
        }.toByteArray()
        val source = LocalZip.read(bytes.inputStream(), directory) {}
        val draft = TransferPickerState.create(directory)
        draft.save(account, PickerKind.Extract, zip = source.selection(uri, setOf("one.txt"), "example"))
        val pending = recreate(draft)
        pending.receive(PickerKind.Extract, listOf(uri))
        val zip = checkNotNull(pending.read(restored).zip)
        assertThrows(IllegalArgumentException::class.java) { LocalZip.reopen(directory, zip.copy(staged = "../x")) {} }
        LocalZip.reopen(directory, zip) {}.use { assertEquals("one.txt", it.members.single().path) }
        assertThrows(IllegalArgumentException::class.java) { LocalZip.reopen(directory, zip) {} }
        pending.clear()
    }

    @Test fun restoredLibraryKeepsParentObjectsAndRejectsForeignOwners() {
        val root = WorkspaceLocation(Page.Library)
        val steps = listOf(LibraryBrowsePage.Genres, LibraryBrowsePage.Genre("Drama"))
            .map { LibraryRouteState.Child(null, it, LibraryNsfwFilter()) } +
            LibraryRouteState.Child("file42", null, LibraryNsfwFilter())
        val state = LibraryRouteState("one", steps, 3, LibraryBrowseSort.Title, false)
        val raw = checkNotNull(state.encode())
        val next = checkNotNull(LibraryRouteState.decode(raw, "one", detail = true))
        assertEquals(state, next)
        val route = next.applyTo(root)
        assertSame(root, route.parent?.parent?.parent)
        assertEquals("file42", route.libraryFileId)
        assertEquals(LibraryBrowsePage.Genre("Drama"), route.parent?.libraryBrowse)
        assertNull(LibraryRouteState.decode(raw, "another", detail = true))
        assertNull(LibraryRouteState.decode(raw, "one", detail = false))
        assertNull(LibraryRouteState.decode("malformed", "one", detail = true))
    }

    @Test fun miniRecoveryNeverStoresStreamLinksOrOldWatchAuthorization() {
        val route = PlaybackIntents.recoveryRoute(Intent().putExtra("id", "42").putExtra("sources", "temporary")
            .putExtra("watchOwner", "private").putExtra("watchLookup", "ticket").putExtra("restoreId", "one"))
        assertEquals("42", route.getStringExtra("id"))
        assertFalse(route.hasExtra("sources"))
        assertFalse(route.hasExtra("watchOwner"))
        assertFalse(route.hasExtra("watchLookup"))
    }
}
