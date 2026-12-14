package com.snaix.pikpak.sync

import android.content.Context
import com.snaix.pikpak.BackupSettings
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.ScheduledBackupJob
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.library.metatube.sourceDigest
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

// Keep a downloaded choice until reviewed. Never let another device silently disable the
// app lock, expose documents, redirect uploads, or opt this installation into more scopes.
internal class DeviceSettingsSync(private val context: Context, private val owner: String) {
    private val options = context.getSharedPreferences("personal-options-" + sourceDigest(owner), 0)
    private val backup = BackupSettings(context)
    private val keys = listOf("lock", "documents", "backup", "sync")
    private fun local(key: String): JSONObject = when (key) {
        "backup" -> backup.read(owner).let {
            JSONObject().put("enabled", it.enabled).put("source", it.sourceName)
                .put("target", it.target?.id).put("name", it.target?.name)
        }
        "sync" -> JSONObject().put("enabled", options.getBoolean("automatic", true))
            .put("scope", JSONArray(options.syncScope().sorted()))
        else -> {
            val store = if (key == "lock") "app_privacy" else "drive_document_access"
            JSONObject().put("enabled", context.getSharedPreferences(store, 0).getBoolean("enabled", false))
        }
    }

    private fun pending(key: String, current: JSONObject): JSONObject? {
        val raw = options.getString("review.$key", null) ?: return null
        val entry = JSONObject(raw)
        return entry.getJSONObject("value").takeIf { sameRecord(current, entry.getJSONObject("before")) }
    }

    fun pending() = keys.mapNotNull { key -> pending(key, local(key))?.let { key to it } }.toMap()

    private fun scope(row: JSONObject): Set<String> {
        val array = row.getJSONArray("scope")
        require(array.length() in 1..personalGroups.size)
        return (0 until array.length()).map { array.getString(it) }.toSet().also {
            require(personalGroups.containsAll(it) && it.size == array.length())
        }
    }

    fun section() = PersonalSection(SETTINGS_SCOPE, "device", {
        keys.associateWith { key -> local(key).let { pending(key, it) ?: it } }
    }, { key, row ->
        require(key in keys && row.get("enabled") is Boolean)
        if (key == "sync") scope(row)
        if (key == "backup") {
            require(row.getString("source").length <= 1024 && row.optString("name").length <= 1024)
            require(!row.has("target") || row.getString("target").let { it.isEmpty() || personalLibraryFileId.matches(it) })
        }
    }, { edits ->
        val save = options.edit()
        for ((key, change) in edits) {
            if (key !in keys) continue
            val current = local(key)
            if (!sameRecord(pending(key, current) ?: current, change.before)) continue
            val next = change.after
            if (next == null || sameRecord(next, current)) save.remove("review.$key")
            else save.putString("review.$key", JSONObject().put("before", current).put("value", next).toString())
        }
        check(save.commit())
    })

    fun decide(key: String, row: JSONObject, accept: Boolean): Boolean {
        val app = context.applicationContext as DroidApplication
        if (!sameRecord(pending()[key], row) || app.appPrivacy.state.value.locked) return false
        val enabled = row.getBoolean("enabled")
        if (accept) when (key) {
            "lock" -> if (!app.appPrivacy.configure(enabled)) return false
            "documents" -> if (!app.driveDocuments.setEnabled(enabled)) return false
            "sync" -> if (!options.edit().putBoolean("automatic", enabled)
                .putStringSet("scope_v2", scope(row)).commit()) return false
            "backup" -> {
                val target = if (row.has("target")) Folder(row.getString("target"), row.optString("name")) else null
                val policy = backup.read(owner).copy(target = target, tree = null, sourceName = row.getString("source"),
                    enabled = enabled, revision = UUID.randomUUID().toString())
                if (!backup.write(owner, policy)) return false
                ScheduledBackupJob.schedule(context, owner)
            }
        }
        options.edit().remove("review.$key").apply()
        PersonalChanges.notify(owner, SETTINGS_SCOPE)
        return true
    }
}
