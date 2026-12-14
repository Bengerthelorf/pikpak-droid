package com.snaix.pikpak.library.cache

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.AtomicFile
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.LibraryGrouping
import com.snaix.pikpak.library.createBrowseTables
import com.snaix.pikpak.library.invalidateBrowse
import java.io.File
import org.json.JSONObject

/** The helper is shared by the service, activities and widget. Keep it outside Android backup. */
internal class LibraryDatabase private constructor(context: Context, path: File) :
    SQLiteOpenHelper(context.applicationContext ?: context, path.absolutePath, null, 1) {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE imported(owner TEXT, domain TEXT, PRIMARY KEY(owner,domain)) WITHOUT ROWID")
        db.execSQL("""CREATE TABLE records(owner TEXT, domain TEXT, section TEXT, id TEXT,
            target TEXT, body TEXT NOT NULL, PRIMARY KEY(owner,domain,section,id)) WITHOUT ROWID""")
        db.execSQL("CREATE INDEX by_target ON records(owner,domain,section,target) WHERE target IS NOT NULL")
        createBrowseTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unsupported library upgrade")

    fun <T> transaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    }

    val contentRevision = java.util.concurrent.atomic.AtomicLong()
    fun changed(owner: String?, domain: String) {
        if (domain == "home" || domain == "sync" || domain == "groups") return
        contentRevision.incrementAndGet()
        // Expire only the small first-page projection. Never serve deleted or reclassified cards.
        writableDatabase.delete("records", "domain='home'" + if (owner == null) "" else " AND owner=?",
            owner?.let { arrayOf(it) })
    }

    val grouping = LibraryGrouping(this)
    private val ready = mutableMapOf<Pair<String,String>,LibraryRecords>()

    @Synchronized fun records(owner: String, domain: String, migrate: (LibraryRecords) -> List<File>): LibraryRecords {
        require(owner.isNotBlank())
        val key = owner to domain
        ready[key]?.let { return it }
        val rows = LibraryRecords(this, owner, domain)
        val db = writableDatabase
        val obsolete = transaction {
            if (db.rawQuery("SELECT 1 FROM imported WHERE owner=? AND domain=?", arrayOf(owner, domain))
                    .use { it.moveToFirst() }) emptyList()
            else migrate(rows).also {
                db.execSQL("INSERT INTO imported VALUES(?,?)", arrayOf(owner,domain))
            }
        }
        // Never remove legacy records before the rows and import marker commit together.
        obsolete.forEach { AtomicFile(it).delete() }
        ready[key] = rows
        return rows
    }

    fun owners(domain: String, section: String): List<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT owner FROM records WHERE domain=? AND section=?", arrayOf(domain, section),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    @Synchronized fun clear(domain: String, owner: String?, keep: Set<String> = emptySet()) {
        val args = mutableListOf(domain)
        val where = buildString {
            append("domain=?")
            if (owner != null) { append(" AND owner=?"); args.add(owner) }
            if (keep.isNotEmpty()) {
                append(" AND section NOT IN (${keep.joinToString { "?" }})")
                args.addAll(keep)
            }
        }
        changed(owner, domain)
        writableDatabase.delete("records", where, args.toTypedArray())
        ready.filterKeys { it.second == domain && (owner == null || it.first == owner) }.values.forEach { it.reset() }
        invalidateBrowse(owner)
    }

    companion object {
        private val helpers = mutableMapOf<File, LibraryDatabase>()
        @Synchronized fun get(context: Context): LibraryDatabase {
            val path = File(context.noBackupFilesDir, "library.sqlite")
            return helpers.getOrPut(path) { LibraryDatabase(context, path) }
        }
    }
}

internal class LibraryRecords(private val helper: LibraryDatabase, val owner: String, private val domain: String) {
    private val scope = arrayOf(owner, domain)
    private val db get() = helper.writableDatabase
    fun <T> edit(block: LibraryRecords.() -> T) = helper.transaction { block() }
    // Each section has one decoder. Only re-read changed keys after a commit (or rollback).
    // Snapshots handed to UI callers stay immutable. Rich documents are always single-row reads.
    private class Snapshot(val values: Map<String,Any>, val dirty: MutableSet<String> = hashSetOf())
    private val snapshots = linkedMapOf<String,Snapshot>()
    fun reset() = snapshots.clear()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> cached(section: String, decode: (JSONObject) -> T): Map<String,T> {
        val previous = snapshots[section]
        if (previous != null && previous.dirty.isEmpty()) return previous.values as Map<String,T>
        val values = previous?.values?.toMutableMap() ?: mutableMapOf()
        previous?.dirty?.forEach(values::remove)
        for ((id,body) in texts(section,previous?.dirty)) values[id] = decode(JSONObject(body))
        if (snapshots.size >= 8 && previous == null) snapshots.remove(snapshots.keys.first())
        snapshots[section] = Snapshot(values)
        return values as Map<String,T>
    }

    fun put(section: String, id: String, body: JSONObject, target: String? = null) =
        putText(section,id,body.toString(),target)
    fun putText(section: String, id: String, body: String, target: String? = null) {
        helper.changed(owner, domain)
        snapshots[section]?.dirty?.add(id)
        db.execSQL("INSERT OR REPLACE INTO records VALUES(?,?,?,?,?,?)", arrayOf(owner,domain,section,id,target,body))
    }
    fun deleteSection(section: String) {
        snapshots.remove(section)
        db.delete("records", "owner=? AND domain=? AND section=?", scope + section)
    }
    fun remove(section: String, id: String) {
        helper.changed(owner, domain)
        snapshots[section]?.dirty?.add(id)
        db.delete("records","owner=? AND domain=? AND section=? AND id=?",scope + section + id)
    }
    fun hasTarget(section: String, target: String) = db.rawQuery(
        "SELECT 1 FROM records WHERE owner=? AND domain=? AND section=? AND target=? LIMIT 1",
        scope + section + target).use { it.moveToFirst() }
    fun get(section: String, id: String): JSONObject? = db.rawQuery(
        "SELECT body FROM records WHERE owner=? AND domain=? AND section=? AND id=?",
        scope + section + id).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
    fun texts(section: String, ids: Collection<String>? = null): Map<String,String> = buildMap {
        fun read(keys: List<String>?) {
            val filter = if (keys == null) "" else " AND id IN (${keys.joinToString { "?" }})"
            db.rawQuery("SELECT id,body FROM records WHERE owner=? AND domain=? AND section=?$filter",
                scope + section + keys.orEmpty()).use { while (it.moveToNext()) put(it.getString(0),it.getString(1)) }
        }
        if (ids == null) read(null) else ids.chunked(400).forEach(::read)
    }
}

internal fun File.legacyRecords(): List<File> {
    val names = list() ?: if (exists()) error("Cannot read library directory") else return emptyList()
    return names.map { it.removeSuffix(".bak") }.distinct().filter { it.endsWith(".json") }.map { File(this,it) }
}

internal fun File.legacyObject() = JSONObject(AtomicFile(this).readFully().decodeToString())

internal class ProviderRecords(context: Context, private val provider: String) {
    private val helper = LibraryDatabase.get(context)
    private val root = File(context.noBackupFilesDir, "$provider/matches")
    fun rows(owner: String) = helper.records(owner,provider) { rows ->
        File(root,digestKey(owner)).legacyRecords().onEach { file ->
            rows.put("match",file.nameWithoutExtension,file.legacyObject())
        }
    }
    fun get(owner: String, id: String) = rows(owner).get("match",digestKey(id))
    fun put(owner: String, id: String, value: JSONObject) = rows(owner).put("match",digestKey(id),value)
    fun <T : Any> read(owner: String, ids: Sequence<String>, parse: (JSONObject) -> T?): Map<String,T> {
        val stored = rows(owner).cached("match") { it }
        if (stored.isEmpty()) return emptyMap()
        return buildMap {
            for (id in ids) stored[digestKey(id)]?.let(parse)?.let { put(id,it) }
        }
    }
    fun forget(owner: String) {
        File(root,digestKey(owner)).deleteRecursively()
        helper.clear(provider,owner)
    }
}
