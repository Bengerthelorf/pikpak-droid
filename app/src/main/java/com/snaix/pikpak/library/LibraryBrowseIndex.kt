package com.snaix.pikpak.library

import android.database.sqlite.SQLiteDatabase
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.cache.LibraryDatabase
import com.snaix.pikpak.workspace.screenTitleKey
import java.util.Locale

internal fun createBrowseTables(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE works(owner TEXT, id TEXT, category TEXT, added INTEGER, title TEXT,
        fingerprint TEXT, PRIMARY KEY(owner,id))""")
    db.execSQL("CREATE INDEX shelves ON works(owner,category,added DESC,title)")
    db.execSQL("CREATE TABLE versions(owner TEXT,file TEXT,work TEXT,season INTEGER,episode INTEGER,PRIMARY KEY(owner,file)) WITHOUT ROWID")
    db.execSQL("CREATE INDEX episodes ON versions(owner,work,season,episode)")
    db.execSQL("CREATE TABLE facets(owner TEXT,kind TEXT,name TEXT,work TEXT,PRIMARY KEY(owner,kind,name,work)) WITHOUT ROWID")
    db.execSQL("CREATE INDEX work_facets ON facets(owner,work)")
    db.execSQL("CREATE VIRTUAL TABLE titles USING fts4(words,tokenize=unicode61)")
}

@Synchronized internal fun LibraryDatabase.invalidateBrowse(owner: String?) {
    previous.remove(this)
    transaction { clearBrowse(owner) }
}

private fun LibraryDatabase.clearBrowse(owner: String?) {
    val db = writableDatabase
    val where = if (owner == null) null else "owner=?"
    val args = owner?.let { arrayOf(it) }
    db.delete("titles",if (where == null) null else "docid IN (SELECT rowid FROM works WHERE owner=?)",args)
    for (table in listOf("works","versions","facets")) db.delete(table,where,args)
}

internal data class LibraryShelves(
    val categories: Map<LibraryCategory,List<LibraryWork>>,
    val genres: Map<String,List<LibraryWork>>,
    val actors: Map<String,Set<String>>,
    val tags: Map<String,Set<String>>,
    val search: Pair<String,Set<String>>?,
)

// Derived, disposable rows. Compute them on the account IO dispatcher. Never query SQLite in a view.
private data class IndexedLibrary(val data: LibraryPresentation, val credits: Map<String,List<String>>, val shelves: LibraryShelves)

// Serialized with the SQLite writer. Publish the memo only after the transaction succeeds.
private val previous = java.util.WeakHashMap<LibraryDatabase,IndexedLibrary>()

@Synchronized internal fun LibraryDatabase.index(data: LibraryPresentation, term: String,
    credits: Map<String,List<String>>): LibraryShelves {
    val last = previous[this]?.takeIf { it.data.owner == data.owner }
    if (last != null && last.credits == credits && last.data.sameCatalog(data)) {
        return last.shelves.copy(search = search(data.owner,term))
    }
    val result = transaction { updateIndex(data,term,credits,last) }
    previous[this] = IndexedLibrary(data,credits,result)
    return result
}

private fun LibraryPresentation.sameCatalog(other: LibraryPresentation) =
    works === other.works && categoryOverrides == other.categoryOverrides && tmdb == other.tmdb && tmdbLinks == other.tmdbLinks &&
        metaTube == other.metaTube && thePornDb == other.thePornDb &&
        nsfwBindings == other.nsfwBindings && thePornDbNsfwBindings == other.thePornDbNsfwBindings

private fun LibraryPresentation.unchanged(work: LibraryWork, old: LibraryPresentation) =
    categoryOverrides == old.categoryOverrides && old.workContaining(work.media.first().file.id) == work && work.media.all { item ->
        val id = item.file.id
        tmdb[id] == old.tmdb[id] && tmdbLinks[id] == old.tmdbLinks[id] &&
            metaTube[id] == old.metaTube[id] && thePornDb[id] == old.thePornDb[id] &&
            nsfwBindings[id] == old.nsfwBindings[id] && thePornDbNsfwBindings[id] == old.thePornDbNsfwBindings[id]
    }

private fun LibraryDatabase.updateIndex(data: LibraryPresentation, term: String,
    credits: Map<String,List<String>>, last: IndexedLibrary?): LibraryShelves {
    val db = writableDatabase
    val owner = data.owner
    val old = mutableMapOf<String,String>()
    db.rawQuery("SELECT id,fingerprint FROM works WHERE owner=?",arrayOf(owner)).use {
        while (it.moveToNext()) old[it.getString(0)] = it.getString(1)
    }
    fun remove(id: String) {
        val args = arrayOf(owner,id)
        db.delete("titles","docid IN (SELECT rowid FROM works WHERE owner=? AND id=?)",args)
        db.delete("versions","owner=? AND work=?",args)
        db.delete("facets","owner=? AND work=?",args)
        db.delete("works","owner=? AND id=?",args)
    }
    val ids = data.works.associateBy { it.media.first().file.id }
    for (id in old.keys - ids.keys) remove(id)
    for ((id,work) in ids) {
        if (id in old && last != null && credits == last.credits && data.unchanged(work,last.data)) continue
        val category = data.categoryOf(work)
        val adult = data.nsfwMetadata(work)
        val genres = if (data.isNsfw(work)) emptyList() else data.genres(work)
        val people = data.tmdbIdentity(work)?.let { credits[it.key] }.orEmpty()
        val facets = mapOf("genre" to genres,"actor" to (adult?.cast ?: work.local?.cast ?: people),"tag" to adult?.genres.orEmpty())
        val title = data.displayTitle(work)
        val words = (listOfNotNull(title, work.title, data.tmdbMatch(work)?.originalTitle) + facets.values.flatten() + work.media.map { it.file.name })
            .distinct().joinToString("\n") { screenTitleKey(it) }
        val added = work.media.mapNotNull { it.file.createdAt }.maxOrNull()?.toEpochMilli()
        val versions = work.media.map { item ->
            val part = item.binding?.part ?: item.parsed.part
            Triple(item.file.id,part?.season,part?.episode)
        }
        val fingerprint = digestKey(category.name,added.toString(),title,words,facets.toString(),versions.toString())
        if (old[id] == fingerprint) continue
        if (id in old) remove(id)
        db.execSQL("INSERT INTO works VALUES(?,?,?,?,?,?)",arrayOf<Any?>(owner,id,category.name,added,title,fingerprint))
        db.execSQL("INSERT INTO titles(docid,words) SELECT rowid,? FROM works WHERE owner=? AND id=?",arrayOf(words,owner,id))
        for ((file,season,episode) in versions) db.execSQL("INSERT OR REPLACE INTO versions VALUES(?,?,?,?,?)",
            arrayOf<Any?>(owner,file,id,season,episode))
        for ((kind,names) in facets) for (name in names.distinct()) {
            db.execSQL("INSERT INTO facets VALUES(?,?,?,?)",arrayOf(owner,kind,name,id))
        }
    }
    val categories = linkedMapOf<LibraryCategory,MutableList<LibraryWork>>()
    db.rawQuery("SELECT category,id FROM works WHERE owner=? ORDER BY category,added DESC,title",arrayOf(owner)).use {
        while (it.moveToNext()) categories.getOrPut(LibraryCategory.valueOf(it.getString(0))) { mutableListOf() }
            .add(ids.getValue(it.getString(1)))
    }
    val genres = linkedMapOf<String,MutableList<LibraryWork>>()
    val actors = mutableMapOf<String,MutableSet<String>>()
    val tags = mutableMapOf<String,MutableSet<String>>()
    db.rawQuery("SELECT kind,name,work FROM facets WHERE owner=?",arrayOf(owner)).use {
        while (it.moveToNext()) {
            val name = it.getString(1)
            val id = it.getString(2)
            when (it.getString(0)) {
                "genre" -> genres.getOrPut(name) { mutableListOf() }.add(ids.getValue(id))
                "actor" -> actors.getOrPut(name.trim().lowercase(Locale.ROOT)) { mutableSetOf() }.add(id)
                "tag" -> tags.getOrPut(name.trim().lowercase(Locale.ROOT)) { mutableSetOf() }.add(id)
            }
        }
    }
    // Preserve the library's poster selection order regardless of SQLite's index traversal.
    val order = ids.keys.withIndex().associate { it.value to it.index }
    genres.values.forEach { members -> members.sortBy { order[it.media.first().file.id] } }
    return LibraryShelves(categories, genres, actors, tags, search(owner, term))
}

internal fun LibraryDatabase.search(owner: String, term: String): Pair<String,Set<String>>? {
    val query = screenTitleKey(term)
    if (query.isBlank()) return null
    // Preserve substring and CJK matching alongside token search. Never interpret user text as FTS syntax.
    val tokens = Regex("[\\p{L}\\p{N}]+").findAll(query).take(16).joinToString(" ") { "\"${it.value}\"" }
    val matches = mutableSetOf<String>()
    val join = "SELECT w.id FROM works w JOIN titles t ON t.docid=w.rowid WHERE w.owner=? AND "
    fun collect(condition: String, value: String) {
        readableDatabase.rawQuery(join + condition,arrayOf(owner,value)).use {
            while (it.moveToNext()) matches.add(it.getString(0))
        }
    }
    if (tokens.isNotEmpty()) collect("t.words MATCH ?",tokens)
    collect("instr(t.words,?)>0",query)
    return query to matches
}
