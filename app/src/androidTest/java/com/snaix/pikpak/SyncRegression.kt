package com.snaix.pikpak

import android.content.Context
import android.content.ContextWrapper
import com.snaix.pikpak.library.tmdb.TmdbCatalog
import com.snaix.pikpak.library.metatube.MetaTubeConfigStore
import com.snaix.pikpak.library.metatube.MetaTubeConnection
import com.snaix.pikpak.library.metatube.SourceCatalog
import com.snaix.pikpak.settings.APPEARANCE_SYSTEM_COLORS
import com.snaix.pikpak.settings.APPEARANCE_THEME
import com.snaix.pikpak.settings.ThemeMode
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.cloud.Gateway
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.metatube.MetadataSourceSync
import com.snaix.pikpak.sync.*
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun syncRegression(ctx: Context) {
    val drive=TestDrive()
    val x=UUID.randomUUID().toString()
    val y=UUID.randomUUID().toString()
    val a=SyncVault(ctx,x)
    val b=SyncVault(ctx,y)
    val pass=UUID.randomUUID().toString().toCharArray()
    check(a.mode(drive) == BackupMode.Empty)
    a.unlock(drive,pass,true)
    check(b.mode(drive) == BackupMode.Encrypted)
    check(runCatching {b.unlock(drive,"wrong-password".toCharArray(),false)}.isFailure && !b.unlocked)
    b.unlock(drive,pass,false)
    val access=a.access(drive)
    MetadataSourceSync(ctx,x).sync(access)
    val body=checkNotNull(drive.body(".pikpak-droid/media-library/sources/builtin/javbus.json"))
    check(!body.contains("SSNI-776") && b.access(drive).open("javbus.json",body).contains("SSNI-776"))
    check(runCatching {access.open("other.json",body)}.isFailure)
    MetadataSourceSync(ctx,y).sync(b.access(drive))
    check(runCatching { access.credentials().open("javbus.json",body) }.isFailure)
    val damaged = org.json.JSONObject(body)
    val text = damaged.getString("ciphertext")
    damaged.put("ciphertext", (if (text.first() == 'A') "B" else "A") + text.drop(1))
    check(runCatching { access.open("javbus.json", damaged.toString()) }.isFailure)
    settingsRegression(ctx, drive, x, access, b.access(drive), true)
    personalRegression(ctx, drive, access, b.access(drive))
    val encrypted = a.backupFolders(drive)
    check(encrypted.values.single() == VAULT_ROOT)
    fun mkdir(name: String, parent: String = "") =
        (drive.call("mkdir", "parent" to parent, "name" to name) as JSONObject).getString("id")
    check(runCatching { b.connectPlain(drive, BackupMode.Plain) }.isFailure)
    val other = mkdir(".pikpak-droid-extra")
    val nested = mkdir(VAULT_ROOT, other)
    val writes = drive.writes
    check(runCatching { a.clearBackups(drive, mapOf(other to VAULT_ROOT)) }.isFailure)
    check(a.unlocked && drive.writes == writes)
    val confirmed = a.backupFolders(drive)
    check(confirmed == encrypted)
    drive.ignoreRemoval = true
    check(runCatching { a.clearBackups(drive, confirmed) }.isFailure)
    check(!a.unlocked && a.backupFolders(drive) == confirmed)
    drive.ignoreRemoval = false
    a.clearBackups(drive, confirmed)
    check(a.backupFolders(drive).isEmpty() && a.mode(drive) == BackupMode.Empty)
    check(drive.exists(other) && drive.exists(nested))
    check(runCatching { b.access(drive) }.isFailure)
    check(runCatching { a.clearBackups(drive, emptyMap()) }.isFailure)
    a.unlock(drive, UUID.randomUUID().toString().toCharArray(), true)
    MetadataSourceSync(ctx,x).sync(a.access(drive))
    check(runCatching { b.access(drive) }.isFailure)
    a.lock()
    check(!a.unlocked && runCatching {a.access(drive)}.isFailure)
    b.lock()
    check(runCatching { b.connectPlain(drive, BackupMode.Plain) }.isFailure)
    a.clearBackups(drive, a.backupFolders(drive))
    val plain = mkdir(VAULT_ROOT)
    mkdir("media-library", plain)
    check(a.mode(drive) == BackupMode.Plain)
    check(runCatching { a.unlock(drive, pass, true) }.isFailure)
    a.connectPlain(drive, BackupMode.Plain)
    check(a.unlocked && !a.encrypted)
    check(a.access(drive).credentials().seal("example.json", "plain".toByteArray()).decodeToString() == "plain")
    MetadataSourceSync(ctx,x).sync(a.access(drive))
    check(checkNotNull(drive.body("$VAULT_ROOT/media-library/sources/builtin/javbus.json")).contains("SSNI-776"))
    b.connectPlain(drive, BackupMode.Plain)
    settingsRegression(ctx, drive, x, a.access(drive), b.access(drive), false)
    personalRegression(ctx, drive, a.access(drive), b.access(drive))
    b.lock()
    a.clearBackups(drive, a.backupFolders(drive))
    b.connectPlain(drive, BackupMode.Empty)
    check(b.unlocked && !b.encrypted && a.mode(drive) == BackupMode.Plain)
    b.lock()
}

private fun personalRegression(ctx: Context, drive: TestDrive, first: SyncAccess, otherDevice: SyncAccess) {
    val suffix=UUID.randomUUID().toString()
    val owner="personal-test-a-"+suffix;val second="personal-test-b-"+suffix;val fresh="personal-test-c-"+suffix
    fun sections(who:String)=(drivePersonalSections(ctx,who)+libraryPersonalSections(ctx,who)+playbackPersonalSections(ctx,who)).associateBy { it.name }
    val a=sections(owner); val b=sections(second); val c=sections(fresh)
    val hash=digestKey("cloud:movie-test")
    val examples=mapOf(
        "roots" to ("folder:folderA" to """{"name":"Movies","follow":true,"metadata":{"automatic":true,"sources":["tmdb","metatube"]},"excluded":["ignored"]}"""),
        "categories" to ("movie:33" to """{"value":"Documentaries"}"""),
        "screen-bindings" to ("movie-test" to """{"title":"Independent movie","year":2004,"partition":"file:movie-test","kind":"Film"}"""),
        "tmdb-matches" to ("movie-test" to """{"id":33,"kind":"Movie"}"""),
        "tmdb-artwork" to ("movie:33" to """{"poster":{"path":"/poster.jpg","type":"Poster"}}"""),
        "metatube-matches" to (digestKey("adult-test") to """{"provider":"JavBus","id":"AA-123","number":"AA-123","local":true}"""),
        "collection" to ("custom" to """{"title":"Watch soon","kind":"Films","watch":"Unwatched","days":30}"""),
        "file-annotations" to ("movie-test" to """{"label":"Green","note":"Note A"}"""),
        "folder-covers" to ("folderA" to """{"items":[{"id":"movie-test"},{"id":"still","parent":"nested","path":["nested"]}]}"""),
        "marks" to (hash to """{"points":[1000,3000],"a":200,"b":800}"""),
        "skips" to (hash to """{"intro":{"start":200,"end":5000}}"""),
        "danmaku-seasons" to (digestKey("season", "dandan", "movie-test") to """{"title":"Season one","episodes":{"Episode:1":698}}"""),
        "danmaku-offsets" to (digestKey("offset", "dandan", "movie-test") to """{"milliseconds":-320}""")
    )
    fun write(s:PersonalSection,key:String,value:JSONObject?) {
        value?.let { s.validate(key,it) }
        s.apply(mapOf(key to PersonalEdit(s.snapshot()[key],value)))
    }
    val sa=PersonalDataSync(ctx,owner); val sb=PersonalDataSync(ctx,second)
    check(examples.keys==a.keys)
    for((name,entry) in examples) {
        try { write(a.getValue(name), entry.first,JSONObject(entry.second)) } catch(e:Exception) { error("fixture $name: $e") }
    }
    sa.sync(first, a.values.toList())
    val writes=drive.writes
    sb.sync(otherDevice, b.values.toList())
    for((name,entry) in examples) {
        check(sameRecord(b.getValue(name).snapshot()[entry.first],JSONObject(entry.second))) { name }
        check(drive.body(".pikpak-droid/${a.getValue(name).directory}/$name.json")!=null)
    }
    sa.sync(first, a.values.toList());check(drive.writes==writes)
    val notes=a.getValue("file-annotations");val other=b.getValue(notes.name)
    write(notes,"moon",JSONObject().put("note","from A"))
    write(other,"sun",JSONObject().put("note","from B"))
    sa.sync(first, a.values.toList());sb.sync(otherDevice, b.values.toList());sa.sync(first, a.values.toList())
    check(notes.snapshot().keys==setOf("moon","sun","movie-test"))
    write(notes,"moon",JSONObject().put("note","A2"));write(other,"moon",JSONObject().put("note","B2"))
    sa.sync(first, a.values.toList());sb.sync(otherDevice, b.values.toList())
    check(other.snapshot().getValue("moon").getString("note")=="A2")
    val archive=PersonalArchive(ctx,second,otherDevice)
    val copies=archive.list()
    val conflict=copies.single { it.conflict && it.path=="drive/file-annotations" }
    archive.prepare(conflict).invoke()
    check(other.snapshot().getValue("moon").getString("note")=="B2")
    check(other.snapshot().containsKey("sun"))
    check(runCatching { archive.prepare(conflict.copy(id="x")) }.isFailure)
    write(other,"moon",JSONObject().put("note","A2"))
    write(notes,"sun",null)
    drive.failPromotion=true
    check(runCatching { sa.sync(first, a.values.toList()) }.isFailure)
    sa.sync(first, a.values.toList());sb.sync(otherDevice, b.values.toList())
    check("sun" !in other.snapshot())
    write(c.getValue(notes.name),"sun",JSONObject().put("note","stale install"))
    PersonalDataSync(ctx,fresh).sync(first, c.values.toList())
    check("sun" !in c.getValue(notes.name).snapshot())
    val bulk = (1..170).associate { "large$it" to PersonalEdit(null,JSONObject().put("note","n".repeat(990))) }
    notes.apply(bulk);sa.sync(first, a.values.toList());sb.sync(otherDevice, b.values.toList())
    check(other.snapshot().getValue("large170").getString("note").length==990)
}

private class TestDrive : Gateway {
    private data class Entry(val id: String, var parent:String, var name:String, val body:String?, val version:Int) {
        fun json() = JSONObject().put("id",id).put("name",name)
            .put("kind",if(body == null) "drive#folder" else "drive#file")
            .put("modified_time", version.toString()).put("created_time",version.toString())
            .put("size",body?.toByteArray()?.size ?: 0)
    }
    private val rows = mutableListOf<Entry>()
    var writes = 0
    var failPromotion = false
    var ignoreRemoval = false
    fun exists(id: String) = rows.any { it.id == id }
    override fun call(operation:String,vararg args:Pair<String,Any?>):Any {
        val a = args.toMap()
        fun s(k:String) = a[k] as String
        fun create(parent:String,name:String,body:String?):Entry {
            check(rows.none { it.parent == parent && it.name == name }) { "Duplicate $name" }
            writes++
            return Entry(UUID.randomUUID().toString(),parent,name,body,writes).also(rows::add)
        }
        return when(operation) {
            "files" -> JSONArray(rows.filter { it.parent == s("parent") }.map { it.json() })
            "mkdir" -> create(s("parent"),s("name"),null).json()
            "upload" -> File(s("path")).let { create(s("parent"),it.name,it.readText()).json() }
            "download" -> { File(s("path")).writeText(rows.single { it.id==s("id") }.body!!); true }
            "text" -> JSONObject().put("text", rows.single{it.id==s("id")}.body).put("truncated",false)
            "rename" -> rows.single { it.id == s("id") }.apply {
                if (failPromotion && name.startsWith(".pending--") && s("name") in setOf("file-annotations.json","example.json")) {
                    failPromotion=false
                    error("interrupted promotion")
                }
                name = s("name"); writes++
            }.json()
            "remove", "trash" -> { val ids=a["ids"] as Collection<*>; if (!ignoreRemoval) rows.removeAll { it.id in ids }; writes++; true }
            "move" -> {
                val ids=a["ids"] as Collection<*>; rows.filter { it.id in ids }.forEach { it.parent = s("parent") }; writes++; true
            }
            else -> error("Unexpected operation $operation ${a.keys}")
        }
    }
    fun body(path:String):String? {
        var parent=""
        var text:String?=null
        for(name in path.trim('/').split('/')) {
            val e=rows.singleOrNull{it.parent==parent && it.name==name} ?: return null
            parent=e.id; text=e.body
        }
        return text
    }
}

private class SettingsFixture(context: Context) : ContextWrapper(context) {
    val owner = "fixture-" + UUID.randomUUID()
    override fun getSharedPreferences(name: String, mode: Int) =
        baseContext.getSharedPreferences("$owner-$name", mode)
    override fun getNoBackupFilesDir() = File(baseContext.noBackupFilesDir, owner).apply { mkdirs() }
}

internal fun paletteSettingsRegression(context: Context) {
    val source = SettingsFixture(context)
    val target = SettingsFixture(context)
    fun appearance(device: SettingsFixture) =
        appSettingsSections(device, device.owner).single { it.name == "appearance" }
    val key = APPEARANCE_SYSTEM_COLORS
    val prefs = target.appearancePreferences()
    check(prefs.edit().putString(APPEARANCE_THEME, ThemeMode.Dark.name).commit())
    val receiver = appearance(target)
    val default = receiver.snapshot().getValue(key)
    check(default.getBoolean("value"))
    check(source.appearancePreferences().edit().putBoolean(key, false).commit())
    val blue = appearance(source).snapshot().getValue(key)
    receiver.validate(key, blue)
    check(runCatching { receiver.validate(key, JSONObject().put("value", "false")) }.isFailure)
    receiver.apply(mapOf(key to PersonalEdit(default, blue)))
    check(!prefs.getBoolean(key, true))
    // The snapshot is stale after the user switches back while a restore is pending.
    check(prefs.edit().putBoolean(key, true).commit())
    receiver.apply(mapOf(key to PersonalEdit(blue, null)))
    check(prefs.contains(key) && prefs.getBoolean(key, false))
    receiver.apply(mapOf(key to PersonalEdit(default, null)))
    check(!prefs.contains(key) && receiver.snapshot().getValue(key).getBoolean("value"))
    check(prefs.getString(APPEARANCE_THEME, null) == ThemeMode.Dark.name)
}

private fun settingsRegression(ctx: Context, drive: TestDrive, sourceOwner: String, api: SyncAccess,
                               second: SyncAccess, encrypted: Boolean) {
    val a = SettingsFixture(ctx)
    val b = SettingsFixture(ctx)
    val scope = a.getSharedPreferences("options", 0)
    scope.edit().putStringSet("scope", setOf("drive", "media-library", "playback")).commit()
    check(SETTINGS_SCOPE in scope.syncScope() && SOURCES_SCOPE in scope.syncScope())
    scope.edit().putStringSet("scope_v2", personalGroups).commit()
    check(scope.syncScope() == personalGroups)
    val tmdb = TmdbCatalog(a)
    val meta = MetaTubeConfigStore(a)
    val sample = UUID.randomUUID().toString()
    meta.save(MetaTubeConnection(android.net.Uri.parse("https://example.org"), sample))
    meta.setRemote(true)
    a.getSharedPreferences("app_privacy", 0).edit().putBoolean("enabled", true).commit()
    val first = PersonalDataSync(a, a.owner)
    val settings = setOf(SETTINGS_SCOPE, CONNECTIONS_SCOPE)
    val archive = PersonalArchive(a, a.owner, api)
    first.sync(api, paths = settings)
    val file = checkNotNull(drive.body("$VAULT_ROOT/connections/services.json"))
    check(file.contains(sample) != encrypted)
    val json = api.personal().open("services.json", file)
    check(json == PersonalDocument(connectionSettings(a).snapshot().toSortedMap()).encode())
    check(JSONObject(json).getJSONObject("records").getJSONObject("metatube").getString("token") == sample)
    check(ctx.getString(R.string.archive_names).split('/').size == 24)
    check(archive.list(settings).isEmpty())
    tmdb.setApplicationTokenEnabled(false)
    meta.setEnabled(false)
    first.sync(api, paths = setOf("drive"))
    check(archive.list(settings).isEmpty())
    first.sync(api, paths = settings)
    val previous = archive.list(settings).singleOrNull { it.path == "settings/providers" } ?: error("provider history " + archive.list(settings).map { it.path })
    check(!previous.conflict)
    val writes = drive.writes
    first.sync(api, paths = settings)
    check(drive.writes == writes)
    val other = PersonalDataSync(b, b.owner)
    other.sync(second, paths = settings)
    check(!TmdbCatalog(b).applicationTokenEnabled && !MetaTubeConfigStore(b).enabled)
    check(MetaTubeConfigStore(b).read()?.token == sample)
    check(DeviceSettingsSync(b, b.owner).pending().getValue("lock").getBoolean("enabled"))
    check(!b.getSharedPreferences("app_privacy", 0).getBoolean("enabled", false))
    other.sync(second, paths = settings)
    check(DeviceSettingsSync(b, b.owner).pending().containsKey("lock"))
    archive.prepare(previous).invoke()
    check(tmdb.applicationTokenEnabled && meta.enabled)
    first.sync(api, paths = settings)
    other.sync(second, paths = settings)
    check(TmdbCatalog(b).applicationTokenEnabled && MetaTubeConfigStore(b).enabled)

    val sources = MetadataSourceSync(ctx, sourceOwner)
    val original = SourceCatalog.settings(ctx, sourceOwner)
    val saved = original.getBoolean("parallelSites")
    SourceCatalog.applySettings(ctx, sourceOwner, original.put("parallelSites", !saved))
    sources.sync(api)
    val sourceHistory = PersonalArchive(ctx, sourceOwner, api)
    val entry = sourceHistory.list(setOf(SOURCES_SCOPE)).singleOrNull { it.path == "sources/settings/metadata" } ?: error("metadata history " + sourceHistory.list().map { it.path } + " saved=$saved current=" + SourceCatalog.settings(ctx,sourceOwner).getBoolean("parallelSites"))
    sourceHistory.restoreSource(entry)
    sources.sync(api)
    check(SourceCatalog.settings(ctx, sourceOwner).getBoolean("parallelSites") == saved)
    meta.clear()
    MetaTubeConfigStore(b).clear()
}
