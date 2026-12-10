package com.snaix.pikpak.player

/** A receiver can report only after it has accepted the same media and the handset has yielded. */
internal class PlaybackEndpoint(owner: String, fileId: String, startMs: Long) {
    class Lease internal constructor(val owner: String, val fileId: String)
    class Handoff internal constructor(internal val from: Lease, val receiver: String)
    data class LocalResume(val lease: Lease, val positionMs: Long)

    private var active: Lease? = Lease(owner, fileId)
    private var pending: Handoff? = null
    private var receiverLease: Lease? = null
    private var position = startMs.coerceAtLeast(0L)

    @Synchronized fun handset(): Lease? = active?.takeUnless { it == receiverLease }

    @Synchronized fun offer(local: Lease, receiver: String): Handoff? {
        if (local != handset() || receiver.isBlank()) return null
        return Handoff(local, receiver).also { pending = it }
    }

    @Synchronized fun cancel(handoff: Handoff) {
        if (pending == handoff) pending = null
    }

    @Synchronized fun accept(handoff: Handoff, receiver: String, handsetPaused: Boolean): Lease? {
        if (!handsetPaused || handoff != pending || handoff.from != active || handoff.receiver != receiver) return null
        pending = null
        return Lease(handoff.from.owner, handoff.from.fileId).also {
            active = it
            receiverLease = it
        }
    }

    @Synchronized fun checkpoint(lease: Lease, positionMs: Long, persist: (Long) -> Unit): Boolean {
        if (lease != active || positionMs < 0) return false
        persist(positionMs)
        position = positionMs
        return true
    }

    @Synchronized fun disconnect(lease: Lease): LocalResume? {
        if (lease != receiverLease || lease != active) return null
        receiverLease = null
        return LocalResume(Lease(lease.owner, lease.fileId).also { active = it }, position)
    }

    @Synchronized fun revoke() {
        active = null
        receiverLease = null
        pending = null
    }
}
