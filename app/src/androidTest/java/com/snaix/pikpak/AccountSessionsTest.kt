package com.snaix.pikpak

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

class AccountSessionsTest {
    private fun fixture(run: (File, TransferHistory, FakeCore) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "account-test-").toFile()
        val name = directory.name
        val history = TransferHistory(context.getSharedPreferences(name, Context.MODE_PRIVATE))
        try {
            run(directory, history, FakeCore())
        } finally {
            directory.deleteRecursively()
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun switchingBackKeepsTheAccountAndRejectsTheOldGeneration() = fixture { directory, history, core ->
        val sessions = AccountSessions(directory)
        val a = sessions.login("a@example.test", "secret", history, core::call)
        val transfer = LocalTransfer("a-only", TaskTab.Download, "fixture.mp4", 1L, TransferProgress(), TransferStatus.Completed)
        history.save(listOf(transfer))
        val b = sessions.login("b@example.test", "secret", history, core::call)
        assertTrue(history.load().isEmpty())
        assertNotEquals(a.account.id, b.account.id)
        val returned = sessions.select(a.account.id, history, core::call)!!
        assertEquals(a.account.id, returned.account.id)
        assertNotEquals(a.generation, returned.generation)
        assertFalse(sessions.isCurrent(a))
        assertTrue(sessions.isCurrent(returned))
        assertEquals(listOf(transfer), history.load())
        assertEquals(a.account.id, AccountSessions(directory).restore(history, core::call)?.account?.id)
    }

    @Test fun failedPasswordLeavesThePreviousAccountSelected() = fixture { directory, history, core ->
        val sessions = AccountSessions(directory)
        val before = sessions.login("a@example.test", "secret", history, core::call)
        assertTrue(runCatching { sessions.login("b@example.test", "wrong", history, core::call) }.isFailure)
        assertEquals(before.account.id, sessions.current.value?.account?.id)
        assertEquals(before.account.id, AccountSessions(directory).restore(history, core::call)?.account?.id)
        assertEquals(before.account.dataScope, history.verifiedAccountScope())
    }

    @Test fun selectingAnUnavailableSessionRestoresThePreviousNativePath() = fixture { directory, history, core ->
        val sessions = AccountSessions(directory)
        val a = sessions.login("a@example.test", "secret", history, core::call)
        val b = sessions.login("b@example.test", "secret", history, core::call)
        assertTrue(File(directory, "pikpak-accounts/${a.account.id}/session.json").delete())
        val failure = runCatching { sessions.select(a.account.id, history, core::call) }.exceptionOrNull()
        assertEquals("auth", (failure as? CloudError)?.code)
        assertEquals(b.account.id, sessions.current.value?.account?.id)
        assertEquals(b.account.dataScope, history.verifiedAccountScope())
        assertEquals("b@example.test", core.call("playback_owner", directory, null, null))
    }

    @Test fun aChangedEmailKeepsTheSameStableAccountAndHistory() = fixture { directory, history, core ->
        core.owners["old@example.test"] = "stable-user-id"
        core.owners["new@example.test"] = "stable-user-id"
        val sessions = AccountSessions(directory)
        val before = sessions.login("old@example.test", "secret", history, core::call)
        val saved = LocalTransfer("known", TaskTab.Download, "fixture.mp4", 1L, TransferProgress(), TransferStatus.Completed)
        history.save(listOf(saved))
        val after = sessions.login("new@example.test", "secret", history, core::call)
        assertEquals(before.account.id, after.account.id)
        assertEquals(before.account.dataScope, after.account.dataScope)
        assertEquals("new@example.test", sessions.profiles().single().email)
        assertEquals(listOf(saved), history.load())
    }

    @Test fun migrationRetainsLegacyScopeAndOtherSessionsSurviveSignOut() = fixture { directory, history, core ->
        history.authenticate("a@example.test") {}
        val legacyScope = history.verifiedAccountScope()
        File(directory, AccountSessions.LEGACY_SESSION).writeText("a@example.test")
        val sessions = AccountSessions(directory)
        val a = sessions.restore(history, core::call)!!
        assertEquals(legacyScope, a.account.dataScope)
        val b = sessions.login("b@example.test", "secret", history, core::call)
        sessions.signOut(history, core::call)
        assertNull(AccountSessions(directory).restore(history, core::call))
        assertEquals(a.account.id, sessions.select(a.account.id, history, core::call)?.account?.id)
        assertFalse(sessions.profiles().any { it.id == b.account.id })
    }

    @Test fun interruptedLegacyMoveResumesBeforeOpeningAccount() = fixture { directory, history, core ->
        history.authenticate("a@example.test") {}
        val legacy = File(directory, AccountSessions.LEGACY_SESSION)
        legacy.writeText("a@example.test")
        val sessions = AccountSessions(directory)
        assertTrue(runCatching {
            sessions.restore(history) { _, _, _, _ -> error("Core interrupted") }
        }.isFailure)
        assertNull(sessions.current.value)
        val account = AccountSessions(directory).restore(history, core::call)?.account
        assertNotNull(account)
        assertEquals(history.verifiedAccountScope(), account?.dataScope)
        assertFalse(legacy.exists())
    }

    @Test fun startingASwitchDiscardsAnInflightResultAndRejectsANewOldRequest() = fixture { directory, history, core ->
        val sessions = AccountSessions(directory)
        val a = sessions.login("a@example.test", "secret", history, core::call)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val request = FutureTask {
            runCatching {
                sessions.access(a) {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    "old result"
                }
            }
        }
        Thread(request).start()
        val switching = FutureTask { sessions.login("b@example.test", "secret", history, core::call) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            sessions.unpublish()
            Thread(switching).start()
            assertTrue(runCatching { sessions.access(a) { error("stale request ran") } }.exceptionOrNull() is CancellationException)
            assertFalse(switching.isDone)
        } finally {
            finish.countDown()
        }
        assertTrue(request.get(5, TimeUnit.SECONDS).exceptionOrNull() is CancellationException)
        val b = switching.get(5, TimeUnit.SECONDS)
        assertEquals("current result", sessions.access(b) { "current result" })
    }

    @Test fun ambiguousLegacyOwnerDoesNotInheritEmailScopedData() = fixture { directory, history, core ->
        history.authenticate("unrelated@example.test") {}
        val oldScope = history.verifiedAccountScope()
        history.save(listOf(LocalTransfer("unconfirmed-transfer", TaskTab.Download, "pending.mp4", 1L,
            TransferProgress(), TransferStatus.Completed)))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences(directory.name, Context.MODE_PRIVATE)
        val unconfirmed = checkNotNull(prefs.getString("history", null))
        try {
            history.authenticate("candidate@example.test") { error("Interrupted native sign-in") }
        } catch (_: IllegalStateException) {
            assertNull(history.verifiedAccountScope())
        }
        File(directory, AccountSessions.LEGACY_SESSION).writeText("candidate@example.test")
        val a = AccountSessions(directory).restore(history, core::call)!!
        assertNotEquals(oldScope, a.account.dataScope)
        assertEquals(a.account.id, a.account.dataScope)
        assertTrue(history.load().isEmpty())
        assertEquals(unconfirmed, prefs.all.entries.single { it.key.startsWith("unassigned_legacy_history:") }.value)
    }

    private class FakeCore {
        val owners = mutableMapOf<String, String>()
        private var owner: String? = null

        fun call(op: String, file: File, email: String?, password: String?): Any? = when (op) {
            "init" -> file.takeIf(File::isFile)?.readText().also { owner = it } != null
            "login" -> {
                if (password != "secret") error("Rejected password")
                val address = checkNotNull(email)
                val id = owners[address] ?: address
                file.writeText(id)
                owner = id
                null
            }
            "logout" -> { file.delete(); owner = null; null }
            "playback_owner" -> owner
            else -> error(op)
        }
    }
}
