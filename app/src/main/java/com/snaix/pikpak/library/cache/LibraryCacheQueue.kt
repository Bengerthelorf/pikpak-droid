package com.snaix.pikpak.library.cache

import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class LibraryCacheItemState { Waiting, Running, Completed }

internal enum class LibraryCacheOutcome { Cached, Matched, DetailsUpdated, Checked, NoMatch, NoDetails, Skipped, Unavailable }

internal data class LibraryCacheQueueEntry(
    val id: String,
    val title: String,
    val state: LibraryCacheItemState = LibraryCacheItemState.Waiting,
    val outcome: LibraryCacheOutcome? = null,
    val sensitive: Boolean = false,
)

internal data class LibraryCacheQueueSnapshot(
    val entries: List<LibraryCacheQueueEntry> = emptyList(),
    val running: Boolean = false,
)

/** A Main-dispatcher cache run keeps its own items until the next run or an account change. */
internal class LibraryCacheQueue(private val scope: CoroutineScope) {
    private val snapshots = MutableStateFlow(LibraryCacheQueueSnapshot())
    val state = snapshots.asStateFlow()
    private var current: Session? = null
    private var publication: Job? = null

    @MainThread
    fun begin(): Session {
        cancelPublication()
        return Session().also {
            current = it
            snapshots.value = LibraryCacheQueueSnapshot(running = true)
        }
    }

    @MainThread
    fun clear() {
        cancelPublication()
        current = null
        snapshots.value = LibraryCacheQueueSnapshot()
    }

    private fun cancelPublication() {
        publication?.cancel()
        publication = null
    }

    internal inner class Session internal constructor() {
        private val items = linkedMapOf<String, LibraryCacheQueueEntry>()

        @MainThread
        fun enqueue(entries: Iterable<Pair<String, String>>, sensitiveIds: Set<String> = emptySet()) {
            if (current !== this) return
            var added = false
            for ((id, title) in entries) {
                val entry = LibraryCacheQueueEntry(id, title, sensitive = id in sensitiveIds)
                if (items.putIfAbsent(id, entry) == null) added = true
            }
            if (added) schedulePublication()
        }

        @MainThread
        fun markSensitive(id: String) {
            val entry = items[id]?.takeUnless(LibraryCacheQueueEntry::sensitive) ?: return
            replace(entry.copy(sensitive = true))
        }

        @MainThread
        fun running(id: String) {
            val entry = items[id]?.takeIf { it.state == LibraryCacheItemState.Waiting } ?: return
            replace(entry.copy(state = LibraryCacheItemState.Running))
        }

        @MainThread
        fun count(outcome: LibraryCacheOutcome) = items.values.count { it.outcome == outcome }

        fun outcome(id: String) = items[id]?.outcome

        @MainThread
        fun complete(id: String, outcome: LibraryCacheOutcome) {
            val entry = items[id]?.takeIf { it.state != LibraryCacheItemState.Completed } ?: return
            replace(entry.copy(state = LibraryCacheItemState.Completed, outcome = outcome))
        }

        @MainThread
        fun finish() {
            if (current !== this) return
            cancelPublication()
            current = null
            snapshots.value = LibraryCacheQueueSnapshot(items.values.map { entry ->
                if (entry.state == LibraryCacheItemState.Running) entry.copy(state = LibraryCacheItemState.Waiting)
                else entry
            })
        }

        private fun replace(entry: LibraryCacheQueueEntry) {
            if (current !== this) return
            items[entry.id] = entry
            schedulePublication()
        }

        private fun schedulePublication() {
            if (publication?.isActive == true) return
            publication = scope.launch {
                delay(PUBLISH_INTERVAL_MS)
                if (current === this@Session) {
                    publication = null
                    snapshots.value = LibraryCacheQueueSnapshot(items.values.toList(), running = true)
                }
            }
        }
    }

    private companion object {
        const val PUBLISH_INTERVAL_MS = 150L
    }
}
