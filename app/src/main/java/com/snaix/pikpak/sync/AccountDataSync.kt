package com.snaix.pikpak.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.account.AccountSessions
import com.snaix.pikpak.cloud.CloudApi
import com.snaix.pikpak.library.metatube.MetadataSourceSync
import com.snaix.pikpak.library.metatube.SourceCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class AccountDataSync(
    private val context: Context, private val accounts: AccountSessions, private val api: CloudApi,
    private val onImported: suspend (AccountSession, Set<String>) -> Unit,
) {
    private val mutex = Mutex()
    private val running = MutableStateFlow<String?>(null)
    val syncing = running.asStateFlow()

    fun options(session: AccountSession) = context.getSharedPreferences(
        "personal-options-" + com.snaix.pikpak.library.metatube.sourceDigest(session.account.dataScope),
        Context.MODE_PRIVATE)

    private fun vault(session: AccountSession) = SyncVault(context, session.account.dataScope)
    fun unlocked(session: AccountSession) = vault(session).unlocked
    fun scope(session: AccountSession) = options(session).syncScope()
    fun encrypted(session: AccountSession) = vault(session).encrypted
    private fun access(session: AccountSession) = vault(session).access(api.boundTo(session))

    suspend fun mode(session: AccountSession) = withContext(Dispatchers.IO) {
        mutex.withLock { vault(session).mode(api.boundTo(session)) }
    }

    suspend fun unlock(session: AccountSession, password: CharArray, create: Boolean) =
        connect(session) { it.unlock(api.boundTo(session), password, create) }

    suspend fun connectPlain(session: AccountSession, expected: BackupMode) =
        connect(session) { it.connectPlain(api.boundTo(session), expected) }

    private suspend fun connect(session: AccountSession, activate: (SyncVault) -> Unit) = withContext(Dispatchers.IO) {
        mutex.withLock {
            accounts.access(session) {}
            activate(vault(session))
            accounts.access(session) {
                options(session).edit().remove("last").remove("failure").apply()
                foreground.value = SystemClock.elapsedRealtime()
            }
        }
    }

    suspend fun lock(session: AccountSession) = withContext(Dispatchers.IO) {
        mutex.withLock { accounts.access(session) { vault(session).lock() } }
    }

    suspend fun backupFolders(session: AccountSession) = withContext(Dispatchers.IO) {
        mutex.withLock { vault(session).backupFolders(api.boundTo(session)) }
    }

    suspend fun clearBackups(session: AccountSession, confirmed: Map<String, String>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            accounts.access(session) {}
            val vault = vault(session)
            try {
                vault.clearBackups(api.boundTo(session), confirmed)
            } finally {
                if (!vault.unlocked) accounts.access(session) {
                    options(session).edit().remove("last").remove("failure").apply()
                }
            }
        }
    }

    suspend fun restoreBuiltin(session: AccountSession, id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!unlocked(session) || SOURCES_SCOPE !in scope(session) || !options(session).getBoolean("automatic", true)) {
                accounts.access(session) { SourceCatalog.resetLocal(context, session.account.dataScope, id) }
                return@withLock
            }
            val sync = MetadataSourceSync(context, session.account.dataScope)
            val job = currentCoroutineContext()
            accounts.access(session) {}
            sync.sync(access(session), reset = id) { action ->
                job.ensureActive()
                accounts.access(session, action)
            }
        }
    }

    suspend fun history(session: AccountSession) = withContext(Dispatchers.IO) {
        mutex.withLock {
            accounts.access(session) {}
            PersonalArchive(context, session.account.dataScope, access(session)).list(scope(session))
        }
    }

    suspend fun restore(session: AccountSession, item: ArchivedSection) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                accounts.access(session) {}
                require(item.path.substringBefore('/') in scope(session))
                val api = access(session)
                val archive = PersonalArchive(context, session.account.dataScope, api)
                if (item.path.startsWith("sources/")) {
                    archive.restoreSource(item)
                    return@withLock
                }
                val operation = archive.prepare(item)
                currentCoroutineContext().ensureActive()
                accounts.access(session) { operation() }
            }
        }
        if (accounts.isCurrent(session)) onImported(session, setOf(item.path))
        personal(session, setOf(when {
            item.path.startsWith("sources/") -> SOURCES_SCOPE
            item.path.startsWith("connections/") -> CONNECTIONS_SCOPE
            else -> item.path
        }))
    }

    private val foreground = MutableStateFlow(0L)

    fun foreground() {
        val now = SystemClock.elapsedRealtime()
        if (foreground.value == 0L || now - foreground.value >= 120_000L) foreground.value = now
    }

    suspend fun personal(session: AccountSession, paths: Set<String>? = null) {
        val changed = mutableSetOf<String>()
        try {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    val job = currentCoroutineContext()
                    accounts.access(session) {}
                    val prefs = options(session)
                    val enabled = scope(session)
                    val selected = paths?.filterTo(mutableSetOf()) { it.substringBefore('/') in enabled }
                        ?: enabled
                    if (selected.isEmpty()) return@withLock
                    running.value = session.account.dataScope
                    try {
                        val connection = access(session)
                        val owner = session.account.dataScope
                        val guard: (() -> Unit) -> Unit = { operation ->
                            job.ensureActive()
                            accounts.access(session, operation)
                        }
                        val failures = mutableListOf<Exception>()
                        fun attempt(block: () -> Unit) {
                            try { block() } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { failures.add(error) }
                        }
                        if (SOURCES_SCOPE in selected) attempt {
                            MetadataSourceSync(context, owner).sync(connection, guard = guard)
                        }
                        if (selected.any { it != SOURCES_SCOPE }) attempt {
                            PersonalDataSync(context, owner).sync(connection, paths = selected, guard = guard,
                                imported = { changed += "${it.directory}/${it.name}" })
                        }
                        failures.firstOrNull()?.let { throw it }
                        accounts.access(session) {
                            val edit = prefs.edit().putLong("last", System.currentTimeMillis())
                            if (paths == null) edit.remove("failure")
                            edit.apply()
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        if (accounts.isCurrent(session)) prefs.edit().putBoolean("failure", true).apply()
                        throw error
                    } finally { running.value = null }
                }
            }
        } finally {
            if (changed.isNotEmpty() && accounts.isCurrent(session)) withContext(Dispatchers.Main.immediate) {
                if (accounts.isCurrent(session)) onImported(session, changed)
            }
        }
    }

    // Called after signOut has released the native session gate.
    suspend fun forget(owner: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            context.deleteSharedPreferences("auto-match-" + com.snaix.pikpak.drive.preview.digestKey(owner))
            context.deleteSharedPreferences("personal-options-" + com.snaix.pikpak.library.metatube.sourceDigest(owner))
            SyncVault(context, owner).lock()
            MetadataSourceSync(context, owner).forget()
            PersonalDataSync(context, owner).forget()
        }
    }

    suspend fun watch() {
        accounts.current.collectLatest { session ->
            SourceCatalog.accountChanged()
            if (session != null) {
                var retryDelay = 5_000L
                while (accounts.isCurrent(session)) {
                    try {
                        watch(session)
                        break
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        delay(retryDelay)
                        retryDelay = (retryDelay * 2).coerceAtMost(15 * 60_000L)
                    }
                }
            }
        }
    }

    private suspend fun watch(session: AccountSession) = coroutineScope {
        val owner = session.account.dataScope
        val events = Channel<Unit>(Channel.CONFLATED)
        val stores = withContext(Dispatchers.IO) {
            mutex.withLock {
                accounts.access(session) {
                    MetadataSourceSync(context, owner).rememberInitialSettings()
                    settingsStores(context, owner) + listOf(
                        context.getSharedPreferences("app_privacy", 0),
                        context.getSharedPreferences("drive_document_access", 0),
                        options(session), context.getSharedPreferences("danmaku_service", Context.MODE_PRIVATE))
                }
            }
        }
        val sourcePrefs = SourceCatalog.preferences(context, owner)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (prefs === options(session) && key !in setOf("scope_v2", "automatic")) return@OnSharedPreferenceChangeListener
            if (key == "report") return@OnSharedPreferenceChangeListener
            PersonalChanges.notify(owner, when (prefs) {
                sourcePrefs -> SOURCES_SCOPE
                stores.last() -> CONNECTIONS_SCOPE
                else -> SETTINGS_SCOPE
            })
        }
        (stores + sourcePrefs).forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        val language = launch {
            com.snaix.pikpak.settings.AppLanguages.changes.drop(1).collect {
                PersonalChanges.notify(owner, "settings/language")
            }
        }
        val providers = listOf(
            com.snaix.pikpak.library.tmdb.TmdbCatalog.revision,
            com.snaix.pikpak.library.metatube.MetaTubeConfigStore.revision,
            com.snaix.pikpak.library.theporndb.ThePornDbConfigStore.revision,
        ).map { revision ->
            launch {
                revision.drop(1).collect {
                    PersonalChanges.notify(owner, SETTINGS_SCOPE)
                    PersonalChanges.notify(owner, CONNECTIONS_SCOPE)
                }
            }
        }
        val changes = launch { SourceCatalog.changes.collect { PersonalChanges.notify(owner, SOURCES_SCOPE) } }
        val edits = launch { PersonalChanges.changes.map { it[owner] }.distinctUntilChanged().collect { events.trySend(Unit) } }
        val resume = launch { foreground.collect { events.trySend(Unit) } }
        try {
            var last = emptyMap<String, Long>()
            drain(events) { force ->
                val now = PersonalChanges.changes.value[owner].orEmpty()
                val dirty = now.keys.filterTo(mutableSetOf()) { now[it] != last[it] }
                if (unlocked(session) && options(session).getBoolean("automatic", true) && (force || dirty.isNotEmpty())) {
                    personal(session, if (force) null else dirty)
                }
                last = now
            }
        } finally {
            (stores + sourcePrefs).forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
            language.cancel()
            providers.forEach { it.cancel() }
            changes.cancel()
            edits.cancel()
            resume.cancel()
            events.close()
        }
    }

    private suspend fun drain(events: Channel<Unit>, action: suspend (Boolean) -> Unit) {
        var lastForeground = -1L
        var retryDelay = 5_000L
        for (event in events) {
            delay(600)
            events.tryReceive()
            val active = foreground.value
            try {
                action(lastForeground != active)
                lastForeground = active
                retryDelay = 5_000L
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                lastForeground = -1
                withTimeoutOrNull(retryDelay) { events.receive() }
                retryDelay = (retryDelay * 2).coerceAtMost(15 * 60_000L)
                events.trySend(Unit)
            }
        }
    }
}
