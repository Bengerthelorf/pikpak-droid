package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.account.AccountCore
import com.snaix.pikpak.account.AccountSessions
import com.snaix.pikpak.transfer.TransferHistory
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AccountRestorationTest {
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        UUID.randomUUID().toString()).apply { mkdirs() }
    private val history = TransferHistory()
    private var authenticated = true
    private val core: AccountCore = { operation, file, email, _ ->
        when (operation) {
            "login" -> file.writeText(checkNotNull(email))
            "init" -> authenticated && file.exists()
            "playback_owner" -> file.readText()
            "logout" -> file.delete()
            else -> error(operation)
        }
    }

    @After fun cleanUp() { directory.deleteRecursively() }

    @Test fun restoresUiButRevokesRequests() {
        val app = AccountSessions(directory)
        val first = app.login("a@example.invalid", "test", history, core)
        val next = AccountSessions(directory)
        val restored = checkNotNull(next.restore(history, core))
        assertEquals(first.restoreId, restored.restoreId)
        assertNotEquals(first.generation, restored.generation)
        assertFalse(next.isCurrent(first))
        assertTrue(next.isCurrent(restored))
        next.login("b@example.invalid", "test", history, core)
        val back = next.select(first.account.id, history, core)
        assertNotEquals(first.restoreId, back.restoreId)
        next.signOut(history, core)
        assertNull(AccountSessions(directory).restore(history, core))
    }

    @Test fun invalidSessionCannotRestoreOldUi() {
        val accounts = AccountSessions(directory)
        val first = accounts.login("a@example.invalid", "test", history, core)
        authenticated = false
        assertNull(accounts.restore(history, core))
        assertNull(accounts.current.value)
        authenticated = true
        assertNotEquals(first.restoreId, checkNotNull(accounts.restore(history, core)).restoreId)
    }
}
