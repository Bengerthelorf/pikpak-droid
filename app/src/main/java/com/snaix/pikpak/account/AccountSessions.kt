package com.snaix.pikpak.account

import android.util.AtomicFile
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.transfer.TransferHistory
import com.snaix.pikpak.transfer.TransferOwnerChanged
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class AccountProfile(
    val id: String,
    val email: String?,
    val dataScope: String,
    val coreOwner: String? = null,
    val legacy: Boolean = false,
)

internal data class AccountSession(
    val account: AccountProfile,
    // Every authentication invalidates live requests, provider URIs and notification actions.
    val generation: String,
    // Only correlates saved UI with the current selection. Never authorize work with it.
    val restoreId: String = generation,
)

internal typealias AccountCore = (operation: String, file: File, email: String?, password: String?) -> Any?

/** Serializes native authentication and binds operations to the account generation that issued them. */
internal class AccountSessions(private val directory: File) {
    private data class Registry(val selected: String?, val profiles: List<AccountProfile>, val restoreId: String? = null)
    private val metadataLock = Any()
    private val registry = AtomicFile(File(directory, "accounts-v1.json"))
    private val sessions = File(directory, "pikpak-accounts")
    private val gate = ReentrantReadWriteLock(true)
    private val changes = Any()
    private val mutableCurrent = MutableStateFlow<AccountSession?>(null)
    val current = mutableCurrent.asStateFlow()

    fun isCurrent(stamp: AccountSession?) = stamp != null && current.value == stamp

    fun <T> access(stamp: AccountSession?, operation: () -> T): T {
        if (!isCurrent(stamp)) throw CancellationException("Account session changed")
        val read = gate.readLock()
        // A caller may already hold the transfer-history read lock.
        if (!read.tryLock()) throw CancellationException("Account session changed")
        try {
            if (!isCurrent(stamp)) throw CancellationException("Account session changed")
            return try {
                operation()
            } finally {
                if (!isCurrent(stamp)) throw CancellationException("Account session changed")
            }
        } finally {
            read.unlock()
        }
    }

    fun unpublish() { mutableCurrent.value = null }

    fun profiles(): List<AccountProfile> = read().profiles

    fun selectedScope(): String? = read().let { saved ->
        saved.profiles.firstOrNull { it.id == saved.selected }?.dataScope
    }

    fun restore(history: TransferHistory, core: AccountCore): AccountSession? = transition {
        val saved = read()
        val legacyFile = File(directory, LEGACY_SESSION)
        val profile = saved.profiles.firstOrNull { it.id == saved.selected }
            ?: if (legacyFile.isFile && saved.profiles.none(AccountProfile::legacy)) {
                val id = UUID.randomUUID().toString()
                val legacy = AccountProfile(id, null, history.verifiedAccountScope() ?: id, legacy = true)
                // Record the destination before the atomic move so retry can use either location.
                write(Registry(id, saved.profiles + legacy))
                legacy
            } else {
                core("init", File(sessions, "empty.json"), null, null)
                return@transition null
            }
        activate(profile, history, core, restoring = true)
    }

    fun select(id: String, history: TransferHistory, core: AccountCore): AccountSession =
        checkNotNull(recoverOnFailure(history, core) {
            val profile = read().profiles.firstOrNull { it.id == id } ?: throw TransferOwnerChanged()
            activate(profile, history, core, requireSession = true)
        })

    fun login(
        email: String, password: String, history: TransferHistory, core: AccountCore,
        expected: AccountProfile? = null,
    ): AccountSession = checkNotNull(recoverOnFailure(history, core) {
        val saved = read()
        val candidate = File(sessions, "login/session.json").apply { parentFile?.mkdirs() }
        try {
            core("login", candidate, email, password)
            val owner = coreOwner(candidate, core)
            val legacyScope = TransferHistory.accountScope(email)
            val profile = when {
                expected != null -> expected
                else -> saved.profiles.firstOrNull { owner != null && it.coreOwner == owner }
                    ?: saved.profiles.firstOrNull {
                        (it.email?.equals(email, ignoreCase = true) == true ||
                            (it.legacy && it.dataScope == legacyScope)) &&
                            (it.coreOwner == null || it.coreOwner == owner || owner == null)
                    }
            }
            if (expected != null && (profile?.coreOwner != null && owner != null && profile.coreOwner != owner ||
                    profile?.email?.equals(email, ignoreCase = true) == false ||
                    profile?.email == null && profile?.coreOwner == null && profile?.dataScope != legacyScope)
            ) throw TransferOwnerChanged()
            val id = profile?.id ?: UUID.randomUUID().toString()
            val confirmed = AccountProfile(id, email, profile?.dataScope ?: id, owner ?: profile?.coreOwner, profile?.legacy == true)
            val target = file(confirmed)
            target.parentFile?.mkdirs()
            val previous = File(candidate.parentFile, "previous.json")
            val replaced = target.isFile
            if (replaced) Files.copy(target.toPath(), previous.toPath(), REPLACE_EXISTING)
            Files.move(candidate.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            try {
                check(core("init", target, null, null) == true)
                commit(confirmed, history)
            } catch (error: Exception) {
                try {
                    if (replaced) Files.move(previous.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    else Files.deleteIfExists(target.toPath())
                } catch (recovery: Exception) {
                    error.addSuppressed(recovery)
                }
                throw error
            }
        } finally {
            // The candidate directory belongs exclusively to this serialized authentication step.
            candidate.parentFile?.deleteRecursively()
        }
    })

    fun signOut(history: TransferHistory, core: AccountCore, cleanup: (AccountProfile) -> Unit = {}) {
        recoverOnFailure(history, core) {
            val saved = read()
            val profile = saved.profiles.firstOrNull { it.id == saved.selected } ?: return@recoverOnFailure null
            core("logout", file(profile), null, null)
            write(Registry(null, saved.profiles.filterNot { it.id == profile.id }))
            history.forget(profile.dataScope)
            cleanup(profile)
            file(profile).parentFile?.deleteRecursively()
            null
        }
    }

    fun selectedProfile(): AccountProfile? = read().let { saved -> saved.profiles.firstOrNull { it.id == saved.selected } }

    private fun activate(
        profile: AccountProfile, history: TransferHistory, core: AccountCore, requireSession: Boolean = false,
        restoring: Boolean = false,
    ): AccountSession? {
        val path = file(profile)
        if (profile.legacy && !path.exists()) {
            val source = File(directory, LEGACY_SESSION)
            if (source.isFile) {
                path.parentFile?.mkdirs()
                Files.move(source.toPath(), path.toPath(), ATOMIC_MOVE)
            }
        }
        val restored = core("init", path, null, null) == true
        if (!restored && requireSession) throw CloudError("auth", appString(R.string.account_sign_in_again))
        val owner = if (restored) coreOwner(path, core) else null
        if (profile.coreOwner != null && owner != null && profile.coreOwner != owner) throw TransferOwnerChanged()
        val result = commit(profile.copy(coreOwner = owner ?: profile.coreOwner), history, restoring && restored)
        return result.takeIf { restored }
    }

    private fun commit(profile: AccountProfile, history: TransferHistory, restoring: Boolean = false): AccountSession {
        history.activate(profile.dataScope)
        val saved = read()
        val previous = saved.profiles.firstOrNull { it.id == saved.selected }
        // A switch back to the same account, a new login or a failed restoration must not revive an old picker.
        val restoreId = saved.restoreId?.takeIf { restoring && previous == profile } ?: UUID.randomUUID().toString()
        if (saved.restoreId != restoreId) {
            write(Registry(profile.id, saved.profiles.filterNot { it.id == profile.id } + profile, restoreId))
        }
        return AccountSession(profile, UUID.randomUUID().toString(), restoreId)
    }

    private fun recoverOnFailure(
        history: TransferHistory, core: AccountCore, change: () -> AccountSession?,
    ): AccountSession? = synchronized(changes) {
        try {
            transition(change)
        } catch (failure: Exception) {
            try {
                restore(history, core)
            } catch (recovery: Exception) {
                failure.addSuppressed(recovery)
            }
            throw failure
        }
    }

    private fun transition(change: () -> AccountSession?): AccountSession? = synchronized(changes) {
        unpublish()
        gate.writeLock().withLock { change().also { mutableCurrent.value = it } }
    }

    private fun read(): Registry = synchronized(metadataLock) {
        val json = try {
            JSONObject(registry.readFully().toString(Charsets.UTF_8))
        } catch (_: FileNotFoundException) {
            return Registry(null, emptyList())
        }
        return Registry(json.stringOrNull("selected"), json.getJSONArray("profiles").objects().map {
            val id = UUID.fromString(it.getString("id")).toString()
            AccountProfile(id, it.stringOrNull("email"), it.getString("scope"), it.stringOrNull("owner"), it.optBoolean("legacy"))
        }, json.stringOrNull("restoreId")?.takeIf { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) })
    }

    private fun write(saved: Registry) = synchronized(metadataLock) {
        val json = JSONObject().put("selected", saved.selected).put("restoreId", saved.restoreId).put("profiles", JSONArray(saved.profiles.map {
            JSONObject().put("id", it.id).put("email", it.email).put("scope", it.dataScope)
                .put("owner", it.coreOwner).put("legacy", it.legacy)
        }))
        val out = registry.startWrite()
        try {
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            registry.finishWrite(out)
        } catch (error: Exception) {
            registry.failWrite(out)
            throw error
        }
    }

    private fun file(profile: AccountProfile) = File(sessions, "${profile.id}/session.json")

    private fun coreOwner(path: File, core: AccountCore): String? =
        try {
            (core("playback_owner", path, null, null) as? String)?.takeIf(String::isNotBlank)
        } catch (error: CloudError) {
            if (error.code !in setOf("owner_unavailable", "request", "unsupported")) throw error
            null
        }

    companion object {
        const val LEGACY_SESSION = "pikpak-session.json"
        private data class Bound(val session: AccountSession?)
        private val binding = ThreadLocal<Bound>()
        fun bind(stamp: AccountSession?): CoroutineContext = binding.asContextElement(Bound(stamp))
        fun captureRequestSession(current: () -> AccountSession?): AccountSession? =
            binding.get().let { if (it == null) current() else it.session }
    }
}
