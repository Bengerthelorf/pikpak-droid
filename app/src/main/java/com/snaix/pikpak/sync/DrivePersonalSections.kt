package com.snaix.pikpak.sync

import android.content.Context
import com.snaix.pikpak.drive.preview.FolderCoverSelections
import com.snaix.pikpak.library.MediaAnnotation
import com.snaix.pikpak.library.MediaLabel
import com.snaix.pikpak.library.MediaLibraryStore
import org.json.JSONObject

internal fun drivePersonalSections(context: Context, owner: String): List<PersonalSection> {
    val library = MediaLibraryStore(context)
    val covers = FolderCoverSelections(context)
    return listOf(
        PersonalSection("drive", "file-annotations",
            snapshot = { library.read(owner).annotations.filterValues { !it.empty }.mapValues { it.value.record() } },
            validate = { id, record -> annotation(id, record) },
            apply = { changes ->
                library.edit(owner, notifyPersonal = false) { account ->
                    val notes = account.annotations.toMutableMap()
                    for ((id, edit) in changes) {
                        val current = notes[id]?.takeUnless { it.empty }?.record()
                        if (!sameRecord(current, edit.before)) continue
                        val value = edit.after?.let { annotation(id, it) }
                        if (value == null) notes.remove(id) else notes[id] = value
                    }
                    account.copy(annotations = notes)
                }
            }),
        PersonalSection("drive", "folder-covers",
            snapshot = { covers.snapshot(owner) },
            validate = covers::validate,
            apply = { covers.applyEdits(owner, it) },
            recoverKeys = { claims, _ -> PersonalRecovery(covers.recoverIds(owner, claims)) }),
    )
}

internal fun validDriveItemId(id: String) = id.isNotBlank() && id != "*" && id.none(Char::isISOControl)

private fun MediaAnnotation.record() = JSONObject().put("label", label?.name).put("note", note)

private fun annotation(id: String, record: JSONObject): MediaAnnotation {
    require(validDriveItemId(id) && record.keys().asSequence().all { it == "label" || it == "note" })
    val note = record.get("note") as? String ?: throw IllegalArgumentException("Invalid file note")
    require(note.length <= 1200)
    val label = if (record.has("label")) MediaLabel.valueOf(record.get("label") as String) else null
    return MediaAnnotation(label, note).also { require(!it.empty) }
}
