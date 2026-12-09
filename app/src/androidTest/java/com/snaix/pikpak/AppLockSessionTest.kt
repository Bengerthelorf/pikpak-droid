package com.snaix.pikpak

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockSessionTest {
    @Test fun defaultOffAndEnabledColdStartLocks() {
        val disabled = AppLockSession(false)
        disabled.lock()
        assertFalse(disabled.state.locked)
        assertNull(disabled.beginChallenge())
        val enabled = AppLockSession(true)
        assertTrue(enabled.state.locked)
    }

    @Test fun screenOffInvalidatesPendingAuthentication() {
        val session = AppLockSession(true)
        val old = checkNotNull(session.beginChallenge())
        assertNull(session.beginChallenge())
        session.lock()
        val next = checkNotNull(session.beginChallenge())
        session.completeChallenge(old, verified = true, visible = true)
        assertTrue(session.state.locked)
        session.completeChallenge(next, verified = true, visible = true)
        assertFalse(session.state.locked)
    }

    @Test fun cancelAndBackgroundResultsKeepTheAppLocked() {
        val session = AppLockSession(true)
        session.completeChallenge(checkNotNull(session.beginChallenge()), verified = false, visible = true)
        assertTrue(session.state.locked)
        session.completeChallenge(checkNotNull(session.beginChallenge()), verified = true, visible = false)
        assertTrue(session.state.locked)
    }
}
