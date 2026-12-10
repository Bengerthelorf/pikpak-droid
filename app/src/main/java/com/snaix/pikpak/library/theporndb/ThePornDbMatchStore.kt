package com.snaix.pikpak.library.theporndb

import android.content.Context
import com.snaix.pikpak.library.LibraryNsfwBinding
import com.snaix.pikpak.library.cache.ProviderRecords
import com.snaix.pikpak.library.metadata.AdultArtwork
import com.snaix.pikpak.library.metatube.metaTubeNumber
import org.json.JSONObject

internal data class ThePornDbLibraryCache(
    val matches: Map<String, ThePornDbMatch> = emptyMap(),
    val nsfwBindings: Map<String, LibraryNsfwBinding> = emptyMap(),
)

internal class ThePornDbMatchStore(context: Context) {
    private val records = ProviderRecords(context,"theporndb")

    fun nsfwBinding(owner: String, fileId: String): LibraryNsfwBinding? = synchronized(lock) {
        records.get(owner,fileId)?.let(::nsfwBinding)
    }

    private fun nsfwBinding(record: JSONObject): LibraryNsfwBinding? =
        metaTubeNumber(record.optString("number"))?.let { LibraryNsfwBinding(it, automatic = true) }

    fun read(owner: String, fileIds: Sequence<String>, includeMetadata: Boolean): ThePornDbLibraryCache = synchronized(lock) {
        val matches = mutableMapOf<String, ThePornDbMatch>()
        val bindings = mutableMapOf<String, LibraryNsfwBinding>()
        for ((id,json) in records.read(owner,fileIds) { it }) {
            bindings[id] = nsfwBinding(json) ?: continue
            if (includeMetadata) ThePornDbMatch.from(json)?.let { matches[id] = it }
        }
        ThePornDbLibraryCache(matches, bindings)
    }

    fun bind(owner: String, fileId: String, match: ThePornDbMatch, epoch: Int): Boolean = synchronized(lock) {
        ThePornDbConfigStore.withCurrentRevision(epoch) {
            records.put(owner,fileId, match.json())
            true
        } ?: false
    }

    fun clearCache(owner: String) = synchronized(lock) {
        try {
            records.rows(owner).edit {
                for ((id,body) in texts("match")) {
                    val number = metaTubeNumber(JSONObject(body).optString("number")) ?: continue
                    put("match",id,JSONObject().put("number",number))
                }
            }
        } finally {
            AdultArtwork.clear()
            ThePornDbConfigStore.invalidateMetadata()
        }
    }

    fun forget(owner: String) = synchronized(lock) { records.forget(owner) }

    private companion object { val lock = Any() }
}
