package com.snaix.pikpak.library.metatube

import com.snaix.pikpak.cloud.CloudFile

private const val NEW = "new"
private const val DELETION = """{"deleted":true}"""
private val pendingName = Regex("""\.pending--([a-z][a-z0-9_-]{0,31})--(new|[0-9a-f]{32})--(put|drop)--([0-9a-f]{32})\.json""")
private val backupName = Regex("""\.previous--([a-z][a-z0-9_-]{0,31})--([0-9a-f]{32})\.json""")

internal data class SourceCloudDocument(val file: CloudFile, val body: String, val identity: String)

/** Session-bound cloud edits. The staged payload, its predecessor and its intended action can
 * all be identified after a crash without a device-specific journal. The account's normal
 * custom source files and settings/metadata.json are encrypted.
 */
internal class SourceSyncDocuments(
    private val drive: SourceSyncDrive, private val parent: String, history: () -> String,
    private val validId: (String) -> Boolean,
    private val validate: (String, String) -> Unit,
    private val onInvalid: (String) -> Unit,
) {
    private val archive by lazy(history)

    fun read(id: String, fresh: Boolean = false): SourceCloudDocument? =
        drive.file(parent, "$id.json")?.let { drive.document(it, drive.read(it, fresh)) }

    fun ids(): Set<String> = drive.files(parent).asSequence().filter { !it.folder && it.name.endsWith(".json") }
        .map { it.name.removeSuffix(".json") }.filter(validId).toSet()

    fun fetch(id: String): SourceCloudDocument? {
        drive.refresh(parent)
        return read(id, fresh = true)
    }

    fun rememberConflict(id: String, body: String?) {
        val content = body ?: DELETION
        val conflict = drive.create(archive, "conflict--$id--${drive.fingerprint(content)}.json", content)
        check(drive.read(conflict, fresh = true) == content) { "Could not verify conflict backup for $id" }
    }

    fun write(id: String, previous: SourceCloudDocument?, body: String?) {
        require(validId(id))
        if (body == previous?.body) return
        check(fetch(id)?.identity == previous?.identity) { "Cloud file changed during synchronization. Retry to merge." }
        val content = body ?: DELETION
        val base = previous?.identity ?: NEW
        val action = if (body == null) "drop" else "put"
        val staged = drive.create(parent, ".pending--$id--$base--$action--${drive.fingerprint(content)}.json", content)
        recover()
        val result = fetch(id)
        check(if (body == null) result == null else result?.body == body) {
            "Cloud file changed during synchronization. Retry to merge."
        }
        check(drive.files(parent).none { it.id == staged.id && pendingName.matches(it.name) })
    }

    fun recover() {
        drive.refresh(parent)
        val pending = drive.files(parent).filter { !it.folder && pendingName.matches(it.name) }
            .sortedWith(compareBy({ it.created }, { it.id }))
        for (file in pending) {
            val (_, id, base, action, digest) = checkNotNull(pendingName.matchEntire(file.name)).groupValues
            if (!validId(id)) continue
            // Another client may already have finished this very operation.
            drive.refresh(parent)
            if (drive.files(parent).none { it.id == file.id && it.name == file.name }) continue
            val payload = drive.read(file)
            if (drive.fingerprint(payload) != digest || (action == "drop" && payload != DELETION)) {
                onInvalid(file.name)
                continue
            }
            if (action == "put") {
                try {
                    validate(id, payload)
                } catch (error: Exception) {
                    onInvalid(file.name)
                    continue
                }
            }
            val previousName = ".previous--$id--$base.json"
            val old = fetch(id)
            if (old != null && old.identity == base) {
                drive.rename(parent, old.file, previousName)
            }
            val current = fetch(id)
            val previous = drive.file(parent, previousName)
            val ownsGap = base == NEW || previous?.let { drive.document(it, drive.read(it)).identity } == base
            if (current == null && ownsGap && action == "put") {
                drive.rename(parent, file, "$id.json")
                check(fetch(id)?.body == payload) { "Waiting for cloud file $id" }
            } else if (current?.file?.id != file.id && drive.files(parent).any { it.id == file.id && it.name == file.name }) {
                if (action == "drop" && current == null && ownsGap) {
                    // A deletion marker never becomes a canonical file.
                    drive.trash(parent, file)
                } else {
                    // A different edit won. Retain the entire staged document.
                    drive.move(parent, file, archive)
                }
            }
        }
        archivePredecessors()
    }

    private fun archivePredecessors() {
        for (file in drive.files(parent).toList()) {
            if (file.folder) continue
            val match = backupName.matchEntire(file.name) ?: continue
            val (id, identity) = match.destructured
            if (!validId(id) || drive.document(file, drive.read(file)).identity != identity) continue
            // Keep the previous file beside a pending edit until recovery has promoted it.
            if (drive.files(parent).any { it.name.startsWith(".pending--$id--$identity--") }) continue
            drive.move(parent, file, archive)
            // Keep two recoverable predecessors. Only roll over files bearing a verifiable
            // fingerprint of their own object id and bytes inside this app's history folder.
            val backups = drive.files(archive).filter { !it.folder && backupName.matchEntire(it.name)?.groupValues?.get(1) == id }
                .sortedWith(compareByDescending<CloudFile> { it.modified }.thenByDescending { it.id })
            for (backup in backups.drop(2)) {
                val token = checkNotNull(backupName.matchEntire(backup.name)).groupValues[2]
                if (drive.document(backup, drive.read(backup)).identity == token) drive.trash(archive, backup)
            }
        }
    }
}
