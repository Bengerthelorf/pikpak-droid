package com.snaix.pikpak.sync

import android.content.Context
import com.snaix.pikpak.library.metatube.SourceSyncDrive
import com.snaix.pikpak.library.metatube.sourceDigest
import com.snaix.pikpak.library.metatube.SourceCatalog
import com.snaix.pikpak.library.metatube.SourceSyncDocuments
import com.snaix.pikpak.library.metatube.validateArchivedSource
import java.io.File
import org.json.JSONObject

private val originalGroups = setOf("drive", "media-library", "playback")
internal val personalGroups = originalGroups + SETTINGS_SCOPE + SOURCES_SCOPE + CONNECTIONS_SCOPE
internal fun android.content.SharedPreferences.syncScope(): Set<String> {
    val saved = getStringSet("scope_v2", null)
    if (saved != null) return saved.intersect(personalGroups).ifEmpty { originalGroups }
    val old = getStringSet("scope", null) ?: originalGroups
    return buildSet {
        addAll(old.intersect(originalGroups))
        if (old.containsAll(originalGroups)) add(SETTINGS_SCOPE)
        if (getBoolean("sources_auto", true)) add(SOURCES_SCOPE)
    }
}

internal data class ArchivedSection(
    val path: String, val id: String, val filename: String, val modified: String, val conflict: Boolean,
)

internal class PersonalArchive(private val context: Context, owner: String, private val api: SyncAccess) {
    private val drive = SourceSyncDrive(api.personal(), File(context.cacheDir, "personal-sync/" + sourceDigest(owner)), MAX_PERSONAL_FILE)
    private val sections = PersonalDataSync(context, owner).sections().associateBy { "${it.directory}/${it.name}" }
    private val pattern = Regex("""(conflict|\.previous)--([a-z][a-z0-9_-]{0,31})--([0-9a-f]{32})\.json""")

    private val sourceDrive = SourceSyncDrive(api, File(context.cacheDir, "metadata-source-sync/" + sourceDigest(owner)))
    private val oldServer = SourceSyncDrive(api.credentials(), File(context.cacheDir, "secure-server/" + sourceDigest(owner)))
    private val sourcePaths = listOf("sources/settings", "sources/builtin", "sources/custom")
    private val serverPath = "connections/credentials"
    private fun storage(group: String) = when (group) {
        in sourcePaths -> sourceDrive
        serverPath -> oldServer
        else -> drive
    }

    private fun folder(group: String): String? {
        val storage = storage(group)
        val parentName = when (group) {
            in sourcePaths -> "media-library"
            serverPath -> "credentials"
            else -> group
        }
        val parent = storage.existingFolder(storage.root, parentName) ?: return null
        val history = storage.existingFolder(parent, ".history") ?: return null
        return if (group in sourcePaths) storage.existingFolder(history, group.substringAfter('/')) else history
    }

    fun list(scope: Set<String> = personalGroups): List<ArchivedSection> {
        listOf(drive, sourceDrive, oldServer).forEach { it.refreshListings() }
        val groups = sections.values.map { it.directory }.distinct() + sourcePaths + serverPath
        val standalone = if (CONNECTIONS_SCOPE in scope) {
            oldServer.existingFolder(oldServer.root, "credentials")?.let { oldServer.file(it, "metatube.json") }
                ?.let { ArchivedSection("$serverPath/metatube", it.id, it.name, it.modified, false) }
        } else null
        return (listOfNotNull(standalone) + groups.filter { it.substringBefore('/') in scope }.flatMap { group ->
            val history = folder(group) ?: return@flatMap emptyList()
            storage(group).files(history).mapNotNull { file ->
                val match = pattern.matchEntire(file.name) ?: return@mapNotNull null
                val id = match.groupValues[2]
                val path = "$group/$id"
                if (file.folder || when (group) {
                    "sources/settings" -> id !in setOf("metadata", "providers")
                    "sources/builtin" -> id !in SourceCatalog.bundled(context)
                    "sources/custom" -> id in SourceCatalog.bundled(context)
                    serverPath -> id != "metatube"
                    else -> path !in sections
                }) return@mapNotNull null
                ArchivedSection(path, file.id, file.name, file.modified, match.groupValues[1] == "conflict")
            }
        }).sortedByDescending { it.modified }
    }

    private fun verified(item: ArchivedSection): String {
        val group = item.path.substringBeforeLast('/')
        val storage = storage(group)
        if (item.path == "$serverPath/metatube" && item.filename == "metatube.json") {
            val directory = requireNotNull(storage.existingFolder(storage.root, "credentials"))
            val saved = requireNotNull(storage.file(directory, item.filename))
            require(saved.id == item.id && !item.conflict)
            return storage.read(saved, fresh = true)
        }
        val file = requireNotNull(storage.file(requireNotNull(folder(group)), item.filename))
        require(file.id == item.id)
        val match = requireNotNull(pattern.matchEntire(file.name))
        require(match.groupValues[2] == item.path.substringAfterLast('/') && item.conflict == (match.groupValues[1] == "conflict"))
        val body = storage.read(file, fresh = true)
        val hash = if (item.conflict) storage.fingerprint(body) else storage.document(file, body).identity
        require(match.groupValues[3] == hash)
        return body
    }

    fun restoreSource(item: ArchivedSection) {
        val group = item.path.substringBeforeLast('/')
        require(group in sourcePaths)
        val kind = group.substringAfter('/')
        val id = item.path.substringAfterLast('/')
        val body = verified(item)
        fun validate(name: String, raw: String) = validateArchivedSource(kind, name, raw, SourceCatalog.bundled(context).keys)
        validate(id, body)
        val library = requireNotNull(sourceDrive.existingFolder(api.root, "media-library"))
        val parent = if (kind == "settings") library else sourceDrive.folder(library, "sources")
        val directory = sourceDrive.folder(parent, kind)
        val docs = SourceSyncDocuments(sourceDrive, directory, { requireNotNull(folder(group)) },
            { it == id }, ::validate) { error("Invalid source history") }
        docs.recover()
        docs.write(id, docs.fetch(id), body)
    }

    // Restore only live records. An old tombstone must never delete a newer local record.
    fun prepare(item: ArchivedSection): () -> Unit {
        val body = verified(item)
        if (item.path == "$serverPath/metatube") {
            val connection = parseServer(JSONObject(body))
            return { com.snaix.pikpak.library.metatube.MetaTubeConfigStore(context).save(connection) }
        }
        val section = sections.getValue(item.path)
        val saved = PersonalDocument.read(section, body).records
        require(saved.isNotEmpty())
        return {
            val before = section.snapshot()
            val edits = saved.mapValues { (key, value) -> PersonalEdit(before[key], value) }
            section.apply(edits)
            val restored = section.snapshot()
            check(saved.all { (key, value) -> sameRecord(restored[key], value) })
        }
    }
}
