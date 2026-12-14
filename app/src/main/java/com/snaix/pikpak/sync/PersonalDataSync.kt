package com.snaix.pikpak.sync

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.library.metatube.SourceSyncDocuments
import com.snaix.pikpak.library.metatube.SourceSyncDrive
import com.snaix.pikpak.library.metatube.checkRuleJsonDepth
import com.snaix.pikpak.library.metatube.sourceDigest
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private const val REMOVED = "-"
internal const val MAX_PERSONAL_FILE = 8 * 1024 * 1024

private fun validKey(key: String) = key.isNotEmpty() && key.length <= 2048 && key.none(Char::isISOControl)

/** Deleted IDs survive a fresh install with stale local records. A genuine later edit can restore one. */
internal class PersonalDocument(
    val records: MutableMap<String, JSONObject> = sortedMapOf(),
    val removed: MutableSet<String> = sortedSetOf(),
) {
    fun put(key: String, value: JSONObject?) {
        if (value == null) {
            records.remove(key)
            removed.add(key)
        } else {
            records[key] = value
            removed.remove(key)
        }
    }

    fun encode() = JSONObject().put("schemaVersion", 1).put("records", JSONObject(records))
        .put("deleted", JSONArray(removed)).toString(2) + "\n"

    companion object {
        fun read(section: PersonalSection, body: String): PersonalDocument {
            checkRuleJsonDepth(body)
            val json = JSONObject(body)
            require(json.get("schemaVersion") == 1) { "Unsupported personal data version" }
            val rows = json.getJSONObject("records")
            val document = PersonalDocument()
            for (key in rows.keys()) {
                require(validKey(key))
                val value = rows.getJSONObject(key)
                section.validate(key, value)
                document.records[key] = value
            }
            val deleted = json.getJSONArray("deleted")
            for (i in 0 until deleted.length()) {
                val key = deleted.get(i) as String
                require(validKey(key) && !rows.has(key))
                document.removed.add(key)
            }
            return document
        }
    }
}

internal class PersonalDataSync(private val context: Context, private val owner: String) {
    private val baseline = File(context.noBackupFilesDir, "secure-personal-sync/" + sourceDigest(owner))
    private val cache = File(context.cacheDir, "personal-sync/" + sourceDigest(owner))

    fun forget() {
        val prefs = context.getSharedPreferences("personal-options-" + sourceDigest(owner), 0)
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("review.") }.forEach { edit.remove(it) }
        edit.apply()
        baseline.deleteRecursively()
        cache.deleteRecursively()
    }

    fun sections() = drivePersonalSections(context, owner) +
        libraryPersonalSections(context, owner) + playbackPersonalSections(context, owner) +
        appSettingsSections(context, owner) + connectionSettings(context)

    fun sync(
        api: SyncAccess,
        sections: List<PersonalSection> = sections(),
        paths: Set<String>? = null,
        guard: (() -> Unit) -> Unit = { it() },
        imported: (PersonalSection) -> Unit = {},
    ) {
        val drive = SourceSyncDrive(api.personal(), cache, MAX_PERSONAL_FILE)
        val errors = mutableListOf<String>()
        for (section in sections) {
            if (paths != null && section.directory !in paths && "${section.directory}/${section.name}" !in paths) continue
            try {
                reconcile(drive, section, guard, imported)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                errors += "${section.directory}/${section.name}.json (${error.message.orEmpty().take(128)})"
            }
        }
        if (errors.isEmpty() && paths == null) drive.pruneCache()
        check(errors.isEmpty()) { errors.joinToString("\n") }
    }

    private fun reconcile(
        drive: SourceSyncDrive, section: PersonalSection, guard: (() -> Unit) -> Unit,
        imported: (PersonalSection) -> Unit,
    ) {
        val ledger = AtomicFile(File(baseline, "${section.directory}/${section.name}.json"))
        val previous = try {
            val json = JSONObject(ledger.readFully().decodeToString())
            json.keys().asSequence().associateWith(json::getString)
        } catch (_: FileNotFoundException) { emptyMap() }
        var local: Map<String, JSONObject> = emptyMap()
        fun snapshot() {
            local = section.snapshot()
            for ((key, value) in local) {
                require(validKey(key))
                section.validate(key, value)
            }
        }
        guard { snapshot() }

        val existing = drive.existingFolder(drive.root, section.directory)
        if (existing == null && local.isEmpty() && previous.isEmpty()) return
        val parent = existing ?: drive.folder(drive.root, section.directory)
        val docs = SourceSyncDocuments(drive, parent, { drive.folder(parent, ".history") },
            { it == section.name }, { _, raw -> PersonalDocument.read(section, raw) },
            { error("Invalid pending update: $it") })
        if (drive.files(parent).any { it.name.startsWith(".pending--${section.name}--") ||
                    it.name.startsWith(".previous--${section.name}--") }) docs.recover()
        val current = docs.read(section.name)
        val remote = current?.let { PersonalDocument.read(section, it.body) } ?: PersonalDocument()
        var preferCloud = emptyMap<String, JSONObject?>()
        section.recoverKeys?.let { recover ->
            guard {
                val recovery = recover(previous.keys + remote.records.keys + remote.removed, previous.keys)
                preferCloud = recovery.preferCloud
                if (recovery.refreshSnapshot) snapshot()
            }
        }
        val edits = mutableMapOf<String, PersonalEdit>()
        val conflicts = PersonalDocument()
        val next = mutableMapOf<String, String>()
        var upload = false
        for (key in previous.keys + local.keys + remote.records.keys + remote.removed) {
            val value = local[key]
            val cloud = remote.records[key]
            val a = value?.let { sourceDigest(canonicalJson(it)) }
            val b = cloud?.let { sourceDigest(canonicalJson(it)) }
            val known = key in previous
            val base = previous[key]?.takeUnless { it == REMOVED }
            val recovered = key in preferCloud && sameRecord(value, preferCloud[key])
            val chooseLocal = when {
                recovered -> false
                a == b -> false
                !known -> b == null && key !in remote.removed
                a == base -> false
                b == base -> true
                else -> false
            }
            if (chooseLocal) {
                remote.put(key, value)
                upload = true
            } else if (a != b) {
                if (!recovered && a != base && (known || value != null)) conflicts.put(key, value)
                edits[key] = PersonalEdit(value, cloud)
            }
            val chosen = if (chooseLocal) a else b
            if (chosen != null) next[key] = chosen
            else if (key in remote.removed) next[key] = REMOVED
        }
        if (conflicts.records.isNotEmpty() || conflicts.removed.isNotEmpty()) {
            docs.rememberConflict(section.name, conflicts.encode())
        }
        if (upload) docs.write(section.name, current, remote.encode())
        guard {
            if (edits.isNotEmpty()) section.apply(edits)
            if (next != previous) {
                val out = ledger.startWrite()
                try {
                    out.write(JSONObject(next).toString().toByteArray())
                    ledger.finishWrite(out)
                } catch (error: Exception) {
                    ledger.failWrite(out)
                    throw error
                }
            }
        }
        if (edits.isNotEmpty()) imported(section)
    }
}
