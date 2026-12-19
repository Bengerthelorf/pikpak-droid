package com.snaix.pikpak

import com.snaix.pikpak.account.AppLockSession
import com.snaix.pikpak.player.EpisodeGeneration
import org.junit.Assert.*
import org.junit.Test

class LifecycleTest {
    @Test fun processRestorationDoesNotUnlockTheApp() {
        val first = AppLockSession(true)
        first.completeChallenge(checkNotNull(first.beginChallenge()), verified = true, visible = true)
        assertFalse(first.state.locked)
        assertTrue(AppLockSession(first.state.enabled).state.locked)
    }

    @Test fun neverUnlockInBackgroundOrAfterRelock() {
        val app = AppLockSession(true)
        val challenge = checkNotNull(app.beginChallenge())
        app.completeChallenge(challenge, verified = true, visible = false)
        assertTrue(app.state.locked)
        val stale = checkNotNull(app.beginChallenge())
        app.lock()
        val fresh = checkNotNull(app.beginChallenge())
        app.completeChallenge(stale, verified = true, visible = true)
        assertTrue(app.state.locked)
        app.completeChallenge(fresh, verified = true, visible = true)
        assertFalse(app.state.locked)
    }

    @Test fun playbackEndOnlyAdvancesOnce() {
        val episodes = EpisodeGeneration()
        val first = episodes.value
        assertTrue(episodes.acceptEnd(first))
        assertFalse(episodes.acceptEnd(first))
        val second = episodes.changed()
        assertFalse(episodes.acceptEnd(first))
        assertTrue(episodes.acceptEnd(second))
    }
}
