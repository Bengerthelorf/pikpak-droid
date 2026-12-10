package com.snaix.pikpak.library.metadata

import androidx.annotation.StringRes
import com.snaix.pikpak.R
import com.snaix.pikpak.transfer.allows
import org.json.JSONArray
import org.json.JSONObject

internal data class LibraryMetadataProvider(val id: String, @StringRes val title: Int) {
    companion object {
        val Tmdb = LibraryMetadataProvider("tmdb", R.string.library_metadata_tmdb)
        val MetaTube = LibraryMetadataProvider("metatube", R.string.library_metadata_metatube)
        val ThePornDb = LibraryMetadataProvider("theporndb", R.string.metadata_theporndb)
        val entries = listOf(Tmdb, MetaTube, ThePornDb)
        private val byId = entries.associateBy(LibraryMetadataProvider::id)

        fun fromId(id: String): LibraryMetadataProvider? = byId[id]
    }
}

internal data class LibraryMetadataPolicy(
    val automatic: Boolean = true,
    val sourceIds: List<String>? = null,
) {
    val usesDefaults get() = sourceIds == null
    val effectiveSourceIds get() = sourceIds ?: defaultSources
    val isAdultOnly get() = sourceIds?.takeIf { it.isNotEmpty() }?.all {
        it == LibraryMetadataProvider.MetaTube.id || it == LibraryMetadataProvider.ThePornDb.id
    } == true

    val searchOrder: List<LibraryMetadataProvider>
        get() = if (automatic) effectiveSourceIds.mapNotNull(LibraryMetadataProvider::fromId) else emptyList()

    // Before a directory is customized, MetaTube remains available for manual matches.
    fun allows(provider: LibraryMetadataProvider) = usesDefaults || provider.id in effectiveSourceIds

    fun priority(provider: LibraryMetadataProvider) = effectiveSourceIds.indexOf(provider.id)
        .takeIf { it >= 0 } ?: Int.MAX_VALUE

    fun json() = JSONObject().put("automatic", automatic).apply {
        sourceIds?.let { put("sources", JSONArray(it)) }
    }

    companion object {
        private val defaultSources = listOf(LibraryMetadataProvider.Tmdb.id)
        private val sourceId = Regex("[a-zA-Z0-9._:-]{1,120}")

        fun from(json: JSONObject?): LibraryMetadataPolicy {
            val stored = json?.optJSONArray("sources")
            val sources = when {
                stored != null -> (0 until stored.length()).mapNotNull { index ->
                    (stored.opt(index) as? String)?.takeIf(sourceId::matches)
                }.distinct()
                else -> legacySources(json?.optString("order"))
            }
            return LibraryMetadataPolicy(json?.optBoolean("automatic", true) ?: true, sources)
        }

        private fun legacySources(order: String?): List<String>? {
            val tmdb = LibraryMetadataProvider.Tmdb.id
            val metaTube = LibraryMetadataProvider.MetaTube.id
            return when (order) {
                "TmdbOnly" -> listOf(tmdb)
                "MetaTubeOnly" -> listOf(metaTube)
                "TmdbFirst" -> listOf(tmdb, metaTube)
                "MetaTubeFirst" -> listOf(metaTube, tmdb)
                else -> null
            }
        }
    }
}
