package com.snaix.pikpak.library

import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.cache.LibraryDatabase
import com.snaix.pikpak.library.metadata.LibraryMetadataPolicy
import com.snaix.pikpak.library.tmdb.TmdbIdentity
import com.snaix.pikpak.workspace.*
import org.json.JSONArray
import org.json.JSONObject

private const val GROUP_FORMAT = 3

/** Persist the resolved editions and seasons. A parser or grouping rule change bumps the format. */
internal class LibraryGrouping(private val db: LibraryDatabase) {
    private data class Inputs(val owner: String, val sources: List<LibrarySource>,
        val bindings: Map<String,ScreenBinding>, val links: Map<String,TmdbIdentity>)
    private var last: Inputs? = null
    private var grouped = emptyList<LibraryWork>()
    private var components = emptyMap<String, List<LibraryWork>>()
    private val parsed = mutableMapOf<String,ScreenTitle>()

    @Synchronized fun resolve(owner: String, account: LibraryAccount, bindings: Map<String,ScreenBinding>,
        links: Map<String,TmdbIdentity>): List<LibraryWork> {
        val inputs = Inputs(owner,account.sources,bindings,links)
        if (inputs == last) return grouped
        if (last?.owner != owner) { parsed.clear(); components = emptyMap() }
        val rows = db.records(owner,"groups") { emptyList() }
        val files = linkedMapOf<String,CloudFile>()
        val signature = JSONArray().put(GROUP_FORMAT)
        for (source in account.sources) {
            signature.put(source.folder.id).put(source.metadata.json()).put(JSONObject(source.folderParents.toSortedMap()))
            for (file in source.files.orEmpty()) {
                files.putIfAbsent(file.id,file)
                signature.put(file.id).put(file.name).put(file.parentId).put(bindings[file.id]?.toString()).put(links[file.id]?.key)
            }
        }
        val key = digestKey(signature.toString())
        val saved = rows.get("state","inputs")
        val old = rows.texts("work")
        val restored = if (saved?.optString("key") == key) runCatching {
            val order = saved.getJSONArray("order")
            List(order.length()) { decode(JSONObject(old.getValue(order.getString(it))),files,bindings) }
        }.getOrNull() else null
        if (restored != null) {
            grouped = restored
            components = emptyMap()
        } else {
            val metadata = account.metadataByFile()
            val parents = account.directoryParents()
            val savedParts = rows.texts("component")
            val nextParts = linkedMapOf<String, List<LibraryWork>>()
            val encoded = mutableMapOf<String, String>()
            val media = files.values.map { file ->
                ScreenMedia(file, parsed.getOrPut(file.name) { parseScreenTitle(file.name) }, bindings[file.id])
            }
            for (part in connected(media, links)) {
                // Include effective policy and grandparent because sibling seasons can merge.
                val fingerprint = digestKey(GROUP_FORMAT.toString(), JSONArray(part.map { item ->
                    val file = item.file
                    JSONArray().put(file.id).put(file.name).put(file.parentId).put(file.parentId?.let(parents::get))
                        .put(item.manual?.toString()).put(links[file.id]?.key).put(metadata.getValue(file.id).json())
                }).toString())
                val reused = components[fingerprint]?.takeIf { works ->
                    works.all { work -> work.media.all { files[it.file.id] == it.file } }
                } ?: savedParts[fingerprint]?.let { ids ->
                    runCatching {
                        val list = JSONArray(ids)
                        List(list.length()) { decode(JSONObject(old.getValue(list.getString(it))), files, bindings) }
                    }.getOrNull()
                }
                val works = reused ?: groupLibraryMedia(part, metadata, parents, links)
                nextParts[fingerprint] = works
                if (reused == null) works.forEach { encoded[it.media.first().file.id] = encode(it).toString() }
            }
            val next = nextParts.values.flatten().sortedBy { screenTitleKey(it.title) }
            val ids = next.map { it.media.first().file.id }
            rows.edit {
                for (id in old.keys - ids.toSet()) remove("work", id)
                for ((id, body) in encoded) if (old[id] != body) putText("work", id, body)
                for (id in savedParts.keys - nextParts.keys) remove("component", id)
                for ((id, works) in nextParts) {
                    val value = JSONArray(works.map { it.media.first().file.id }).toString()
                    if (savedParts[id] != value) putText("component", id, value)
                }
                put("state", "inputs", JSONObject().put("key", key).put("order", JSONArray(ids)))
            }
            grouped = next
            components = nextParts
        }
        parsed.keys.retainAll(files.values.mapTo(hashSetOf(),CloudFile::name))
        last = inputs
        return grouped
    }

    // Every merge rule connects by normalized title (including manual/edition aliases)
    // or confirmed series identity. Taking the transitive closure also handles splits on unlink.
    private fun connected(media: List<ScreenMedia>, links: Map<String, TmdbIdentity>): Collection<List<ScreenMedia>> {
        val parent = IntArray(media.size) { it }
        fun root(index: Int): Int {
            var i = index
            while (parent[i] != i) {
                parent[i] = parent[parent[i]]
                i = parent[i]
            }
            return i
        }
        val first = mutableMapOf<String, Int>()
        media.forEachIndexed { index, item ->
            fun join(key: String) {
                first.putIfAbsent(key, index)?.let { parent[root(index)] = root(it) }
            }
            listOfNotNull(item.parsed.title, item.manual?.title, item.parsed.filmEditionTitle()?.title)
                .forEach { join("title/" + screenTitleKey(it)) }
            filmNumber(item.file.name)?.let { join("catalog/$it") }
            links[item.file.id]?.let { join("identity/" + it.key) }
        }
        return media.indices.groupBy({ root(it) }, { media[it] }).values
    }

    private fun encode(work: LibraryWork) = JSONObject().put("title",work.title).put("year",work.year)
        .put("category",work.category.name).put("metadata",work.metadata.json())
        .put("media",JSONArray(work.media.map { item ->
            val title = item.parsed
            JSONObject().put("id",item.file.id).put("original",title.original).put("title",title.title)
                .put("year",title.year).put("confident",title.confident).put("height",title.height)
                .put("codec",title.codec).put("group",title.releaseGroup).put("kind",title.part?.kind?.name)
                .put("season",title.part?.season).put("episode",title.part?.episode).put("last",title.part?.lastEpisode)
        }))

    private fun JSONObject.number(key: String) = if (isNull(key)) null else getInt(key)
    internal fun decode(row: JSONObject, files: Map<String,CloudFile>, bindings: Map<String,ScreenBinding>): LibraryWork {
        val media = row.getJSONArray("media").objects().map { item ->
            val id = item.getString("id")
            val part = item.stringOrNull("kind")?.let { ScreenPart(ScreenKind.valueOf(it),item.number("season"),
                item.number("episode"),item.number("last")) }
            ScreenMedia(files.getValue(id),ScreenTitle(item.getString("original"),item.getString("title"),
                item.number("year"),part,item.getBoolean("confident"),item.number("height"),
                item.stringOrNull("codec"),item.stringOrNull("group")),bindings[id])
        }
        return LibraryWork(row.getString("title"),row.number("year"),LibraryCategory.valueOf(row.getString("category")),
            media,LibraryMetadataPolicy.from(row.getJSONObject("metadata")))
    }
}
