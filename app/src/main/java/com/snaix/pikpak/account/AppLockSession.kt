package com.snaix.pikpak.account

internal data class AppLockState(
    val enabled: Boolean,
    val locked: Boolean,
    val challenge: Long? = null,
)

/** Process-local authentication. A new process never inherits an unlocked session. */
internal class AppLockSession(enabled: Boolean) {
    var state = AppLockState(enabled, locked = enabled)
        private set
    private var nextChallenge = 0L

    fun configure(enabled: Boolean) {
        check(!state.locked)
        state = AppLockState(enabled, locked = false)
    }

    fun lock() {
        if (state.enabled) state = AppLockState(enabled = true, locked = true)
    }

    fun beginChallenge(): Long? {
        if (!state.locked || state.challenge != null) return null
        return (++nextChallenge).also { state = state.copy(challenge = it) }
    }

    fun completeChallenge(challenge: Long, verified: Boolean, visible: Boolean) {
        if (challenge == state.challenge) {
            state = state.copy(locked = !verified || !visible, challenge = null)
        }
    }
}
