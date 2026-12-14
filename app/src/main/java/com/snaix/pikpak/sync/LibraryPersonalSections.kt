package com.snaix.pikpak.sync

import android.content.Context
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.library.LibraryCollectionStore
import com.snaix.pikpak.library.LibrarySource
import com.snaix.pikpak.library.MediaLibraryStore
import com.snaix.pikpak.library.ScreenBindings
import com.snaix.pikpak.library.cache.LibraryRecords
import com.snaix.pikpak.library.metadata.LibraryMetadataPolicy
import com.snaix.pikpak.library.metatube.MetaTubeMatchStore
import com.snaix.pikpak.library.tmdb.TmdbCatalog
import com.snaix.pikpak.library.withoutExcludedSubtrees
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal const val PERSONAL_LIBRARY = "media-library"
internal val personalLibraryFileId = Regex("[A-Za-z0-9_-]{1,512}")
internal val personalTmdbKey = Regex("(movie|tv):[1-9][0-9]{0,9}")

internal fun libraryPersonalSections(context: Context, owner: String): List<PersonalSection> = buildList {
    add(libraryRoots(context, owner))
    addAll(ScreenBindings(context).personalSections(owner))
    addAll(TmdbCatalog(context).personalSections(owner))
    add(MetaTubeMatchStore(context).personalSection(owner))
    add(LibraryCollectionStore(context).personalSection(owner))
}

/** Read through the owning store's migration and lock. Compare each row inside its write transaction. */
internal fun libraryRecordSection(
    name: String,
    lock: Any,
    rows: () -> LibraryRecords,
    section: String,
    validate: (String, JSONObject) -> Unit,
    project: (JSONObject) -> JSONObject? = { it },
    write: LibraryRecords.(String, JSONObject?) -> Unit = { id, value ->
        if (value == null) remove(section, id) else put(section, id, value)
    },
    afterApply: (Set<String>) -> Unit = {},
): PersonalSection = PersonalSection(PERSONAL_LIBRARY, name, snapshot = {
    synchronized(lock) {
        buildMap {
            for ((id, body) in rows().texts(section)) project(JSONObject(body))?.let { put(id, it) }
        }
    }
}, validate = validate, apply = { edits ->
    val applied = synchronized(lock) {
        rows().edit {
            buildSet {
                for ((id, edit) in edits) {
                    val current = get(section, id)?.let(project)
                    if (sameRecord(current, edit.before) && !sameRecord(current, edit.after)) {
                        write(id, edit.after)
                        add(id)
                    }
                }
            }
        }
    }
    if (applied.isNotEmpty()) afterApply(applied)
})

private val LibrarySource.personalKey get() = if (folder.id.isEmpty()) "root" else "folder:${folder.id}"
private fun rootId(key: String): String {
    if (key == "root") return ""
    require(key.startsWith("folder:"))
    return key.removePrefix("folder:").also { require(personalLibraryFileId.matches(it)) }
}

private fun LibrarySource.personalRoot() = JSONObject().apply {
    if (folder.id.isNotEmpty()) put("name", folder.name)
    put("follow", follow)
    put("metadata", metadata.json())
    put("excluded", JSONArray(excludedFolderIds.sorted()))
}

private fun libraryRoots(context: Context, owner: String): PersonalSection {
    val store = MediaLibraryStore(context)
    fun source(key: String, value: JSONObject, existing: LibrarySource?): LibrarySource {
        val id = rootId(key)
        val folder = Folder(id, if (id.isEmpty()) context.getString(R.string.ui_cloud_drive) else value.getString("name"))
        val policy = LibraryMetadataPolicy.from(value.getJSONObject("metadata"))
        val array = value.getJSONArray("excluded")
        val excluded = List(array.length()) { array.getString(it) }.toSet()
        val follow = value.getBoolean("follow")
        require(folder.name.isNotBlank() && excluded.all { it != id && it.matches(personalLibraryFileId) })
        val next = (existing ?: LibrarySource(folder)).copy(folder = folder, follow = follow, metadata = policy,
            excludedFolderIds = excluded, revision = UUID.randomUUID().toString())
        if (existing == null) return next
        if (excluded != existing.excludedFolderIds) {
            return next.copy(baseline = false, indexRevision = null, otherParents = emptyMap()).withoutExcludedSubtrees()
        }
        return if (follow != existing.follow) next.copy(baseline = false) else next
    }
    return PersonalSection(PERSONAL_LIBRARY, "roots", snapshot = {
        store.read(owner).sources.associate { it.personalKey to it.personalRoot() }
    }, validate = { key, value ->
        require(sameRecord(value, source(key, value, null).personalRoot()))
    }, apply = { edits ->
        store.edit(owner, notifyPersonal = false) { current ->
            val sources = current.sources.associateByTo(linkedMapOf(), LibrarySource::personalKey)
            for ((key, edit) in edits) {
                val previous = sources[key]
                if (!sameRecord(previous?.personalRoot(), edit.before)) continue
                if (edit.after == null) sources.remove(key)
                else sources[key] = source(key, edit.after, previous)
            }
            current.copy(sources = sources.values.toList())
        }
    })
}
