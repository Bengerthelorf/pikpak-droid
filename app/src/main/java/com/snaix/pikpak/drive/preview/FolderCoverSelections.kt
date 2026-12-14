package com.snaix.pikpak.drive.preview

import android.content.Context
import com.snaix.pikpak.drive.DriveListingCache
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.sync.PersonalEdit
import com.snaix.pikpak.sync.sameRecord
import com.snaix.pikpak.sync.validDriveItemId
import org.json.JSONArray
import org.json.JSONObject

internal data class FolderCoverItem(
    val id: String,
    val parentId: String? = null,
    val parentPath: List<String>? = null,
)

/** Local account keys stay on this device. The portable map is keyed by the real drive folder ID. */
internal class FolderCoverSelections(private val context: Context) {
    private val prefs = context.getSharedPreferences("folder_covers", Context.MODE_PRIVATE)
    private fun prefix(owner: String) = digestKey(owner) + "/"

    fun selection(owner: String, folder: String): List<FolderCoverItem> = synchronized(prefs) {
        val record = current(owner, folder, notifyMigration = true) ?: return@synchronized emptyList()
        items(folder, record)
    }

    fun set(owner: String, folder: String, selection: List<FolderCoverItem>) = synchronized(prefs) {
        require(validDriveItemId(folder))
        val record = selection.takeIf { it.isNotEmpty() }?.let {
            JSONObject().put("items", JSONArray(it.distinctBy(FolderCoverItem::id).take(FolderCovers.LIMIT).map { item ->
                JSONObject().put("id", item.id).put("parent", item.parentId).apply {
                    item.parentPath?.let { path -> put("path", JSONArray(path)) }
                }
            })).also { value -> validate(folder, value) }
        }
        if (!sameRecord(current(owner, folder, notifyMigration = true), record)) {
            val key = prefix(owner) + folder
            prefs.edit().putString(key, record?.toString()).apply()
            PersonalChanges.notify(owner, "drive/folder-covers")
        }
    }

    fun validate(folder: String, record: JSONObject) {
        items(folder, record)
    }

    private fun items(folder: String, record: JSONObject): List<FolderCoverItem> {
        require(validDriveItemId(folder) && record.length() == 1)
        val array = record.getJSONArray("items")
        require(array.length() in 1..FolderCovers.LIMIT)
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            require(item.keys().asSequence().all { it == "id" || it == "parent" || it == "path" })
            val id = (item.get("id") as String).also { require(validDriveItemId(it) && it != folder) }
            val parent = if (item.has("parent")) (item.get("parent") as String).also {
                require(validDriveItemId(it) && it != folder && it != id)
            } else null
            val path = if (item.has("path")) item.getJSONArray("path").let { elements ->
                List(elements.length()) { elements.get(it) as String }.also { ids ->
                    require(parent != null && ids.lastOrNull() == parent && ids.distinct() == ids &&
                        ids.all { validDriveItemId(it) && it != id && it != folder })
                }
            } else null
            FolderCoverItem(id, parent, path)
        }.also { require(it.distinctBy(FolderCoverItem::id).size == it.size) }
    }

    // Must hold the preferences lock. Both schemas are in the same file so a migration and removal are atomic.
    private fun current(owner: String, folder: String, notifyMigration: Boolean): JSONObject? {
        val prefix = prefix(owner)
        val key = prefix + folder
        prefs.getString(key, null)?.let { return JSONObject(it) }
        if (!validDriveItemId(folder) || prefs.getBoolean("forgotten/$prefix", false)) return null
        val legacy = digestKey(owner, folder)
        val raw = prefs.getString(legacy, null) ?: return null
        val record = runCatching {
            val old = JSONArray(raw)
            val converted = JSONArray()
            repeat(old.length()) { index ->
                val entry = old.get(index)
                converted.put(if (entry is String) JSONObject().put("id", entry) else entry)
            }
            JSONObject().put("items", converted).also { validate(folder, it) }
        }.getOrNull() ?: return null
        prefs.edit().putString(key, record.toString()).remove(legacy).apply()
        if (notifyMigration) PersonalChanges.notify(owner, "drive/folder-covers")
        return record
    }

    fun snapshot(owner: String): Map<String, JSONObject> {
        val prefix = prefix(owner)
        // Try again once after the first index refresh if the initial pass had only offline fragments.
        val discoveryStage = if (DriveListingCache(context).libraryRevision(owner).first > 0) 1L else 0L
        val legacyKeys = synchronized(prefs) {
            if (prefs.getBoolean("forgotten/$prefix", false) || prefs.getLong("scanned/$prefix", -1) >= discoveryStage) emptySet()
            else prefs.all.keys.filterTo(hashSetOf()) { '/' !in it }
        }
        // Directory discovery can read a large index. Keep those reads outside the UI writer's lock.
        if (legacyKeys.isNotEmpty()) {
            val folders = recoverableCoverFolders(context, owner, legacyKeys)
            synchronized(prefs) {
                folders.forEach { current(owner, it, notifyMigration = false) }
                prefs.edit().putLong("scanned/$prefix", discoveryStage).apply()
            }
        }
        return synchronized(prefs) {
            prefs.all.entries.filter { it.key.startsWith(prefix) }.associate {
                it.key.removePrefix(prefix) to JSONObject(it.value as String)
            }
        }
    }

    /** The cloud document can identify an old folder even after all local directory caches were cleared. */
    fun recoverIds(owner: String, folders: Set<String>): Boolean {
        if (folders.isEmpty()) return false
        val prefix = prefix(owner)
        val stored = synchronized(prefs) {
            if (prefs.getBoolean("forgotten/$prefix", false)) return false
            prefs.all.keys
        }
        if (stored.none { '/' !in it }) return false
        val matches = folders.filter { prefix + it !in stored && validDriveItemId(it) && digestKey(owner, it) in stored }
        return synchronized(prefs) {
            var changed = false
            for (id in matches) {
                if (!prefs.contains(prefix + id) && current(owner, id, notifyMigration = false) != null) changed = true
            }
            changed
        }
    }

    fun applyEdits(owner: String, changes: Map<String, PersonalEdit>) = synchronized(prefs) {
        val prefix = prefix(owner)
        val write = prefs.edit()
        for ((id, edit) in changes) {
            require(validDriveItemId(id))
            if (!sameRecord(current(owner, id, notifyMigration = true), edit.before)) continue
            edit.after?.let { validate(id, it) }
            write.putString(prefix + id, edit.after?.toString())
        }
        check(write.commit())
    }

    fun forget(owner: String) = synchronized(prefs) {
        val prefix = prefix(owner)
        val keys = prefs.all.keys
        val write = prefs.edit().remove("scanned/$prefix")
        keys.filter { it.startsWith(prefix) }.forEach { write.remove(it) }
        // Unidentified hashes can belong to another account. Never recover one for a forgotten scope.
        if (keys.any { '/' !in it }) write.putBoolean("forgotten/$prefix", true)
        check(write.commit())
    }
}
