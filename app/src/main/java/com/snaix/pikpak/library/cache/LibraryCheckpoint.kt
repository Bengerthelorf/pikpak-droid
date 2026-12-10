package com.snaix.pikpak.library.cache

import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.LibraryWork
import org.json.JSONObject

/** A run is resumable only for the same account. Never persist credentials, titles or signed URLs.
 * The live plan is reconstructed from the committed tree. A missing receipt means retry, including
 * work interrupted between a provider write and its receipt (provider writes are idempotent).
 */
internal class LibraryCheckpoint(private val db: LibraryDatabase, private val owner: String) {
    private val rows by lazy { db.records(owner, "sync") { emptyList() } }

    data class Run(val id: String, val source: String?)

    fun pending(): Run? = rows.get("state", "run")?.let { Run(it.getString("id"), it.stringOrNull("source")) }

    fun begin(id: String, source: String?): Run = rows.edit {
        val previous = pending()
        if (previous != null && (source == null || source == previous.source)) previous
        else {
            deleteSection("done")
            put("state", "run", JSONObject().put("id", id).put("source", source))
            Run(id, source)
        }
    }

    fun completed(run: Run): Map<String, LibraryCacheOutcome> = rows.edit {
        if (pending() != run) emptyMap() else texts("done").mapValues { LibraryCacheOutcome.valueOf(it.value) }
    }

    fun record(run: Run, key: String, outcome: LibraryCacheOutcome) {
        if (outcome == LibraryCacheOutcome.Unavailable) return
        rows.edit {
            if (pending() == run) putText("done", key, outcome.name)
        }
    }

    fun finish(run: Run) = rows.edit {
        if (pending() == run) {
            remove("state", "run")
            deleteSection("done")
        }
    }
}

internal class LibraryResume(
    val journal: LibraryCheckpoint,
    val run: LibraryCheckpoint.Run,
    val completed: Map<String, LibraryCacheOutcome>,
) {
    fun key(scope: String, kind: String, work: LibraryWork, identity: String? = null): String =
        digestKey(scope, kind, identity.orEmpty(), work.metadata.json().toString(), work.title,
            work.year.toString(), *work.media.map {
                digestKey(it.file.id, it.file.name, it.file.parentId.orEmpty(), it.file.modified, it.manual.toString())
            }.toTypedArray())
}
