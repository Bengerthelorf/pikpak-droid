package com.snaix.pikpak.library.metatube

import android.content.Context
import android.content.res.AssetManager
import android.content.SharedPreferences
import android.util.AtomicFile
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.settings.appearancePreferences
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** The persisted id survives translations, renames and reordering of the settings rows. */
internal class DeviceSource(
    val id: String,
    val rule: JSONObject,
    val compiledRule: MovieSourceRule?,
    val builtin: Boolean,
    val trustedBuiltin: Boolean,
    val nativeName: String? = null,
) {
    val label = rule.getString("name")
    val key = if (builtin) "metadata_device_$id" else "custom_source_$id"
    val provider = when (id) {
        "jav321" -> "JAV321"
        "javbus" -> "JavBus"
        "missav" -> "MissAV"
        else -> id
    }
    val name get() = id
    val defaultHost = rule.getString("baseUrl").removePrefix("https://").trimEnd('/')
    val test = rule.optJSONObject("test")?.let(SourceTest::parse)
    val description = when (id) {
        "jav321" -> R.string.metadata_device_jav321
        "javbus" -> R.string.metadata_device_bus
        "missav" -> R.string.metadata_device_miss
        else -> R.string.metadata_source_custom
    }

    override fun equals(other: Any?) = other is DeviceSource && id == other.id
    override fun hashCode() = id.hashCode()

    companion object {
        val Jav321 get() = SourceCatalog.original("jav321")
        val JavBus get() = SourceCatalog.original("javbus")
        val MissAv get() = SourceCatalog.original("missav")
    }
}

internal object SourceCatalog {
    const val MAX_RULE_BYTES = 64 * 1024
    const val MAX_CUSTOM = 64
    private const val ASSET_FOLDER = "metadata/sources"
    private val idPattern = Regex("[a-z][a-z0-9_-]{0,31}")
    private lateinit var assets: AssetManager
    private val bundledFiles by lazy {
        assets.list(ASSET_FOLDER).orEmpty().filter { it.endsWith(".json") }.associate { file ->
            file.removeSuffix(".json") to assets.open("$ASSET_FOLDER/$file").bufferedReader().use { it.readText() }
        }.also { require(it.keys.containsAll(listOf("javbus", "jav321", "missav"))) }
    }
    private val originals by lazy {
        bundledFiles.mapValues { (id, raw) -> readRule(raw, id, builtin = true, trusted = true) }
    }
    private data class Snapshot(
        val builtin: Map<String, String>,
        val custom: Map<String, String>,
        val entries: List<DeviceSource>,
        val changedAt: Map<String, Long> = emptyMap(),
        val testBases: Map<String, String> = emptyMap(),
    )
    private var cachedOwner: String? = null
    private var cached: Snapshot? = null
    private val changed = MutableStateFlow(0L)
    val changes = changed.asStateFlow()

    fun initialize(context: Context) { assets = context.applicationContext.assets }
    fun original(id: String): DeviceSource = originals.getValue(id)
    fun bundled(context: Context): Map<String, String> = bundledFiles
    private fun owner(context: Context) =
        (context.applicationContext as DroidApplication).accounts.current.value?.account?.dataScope

    private fun file(context: Context, owner: String) = AtomicFile(
        File(context.noBackupFilesDir, "metadata-sources/${digestKey(owner)}/catalog.json")
    )

    private fun readRule(raw: String, id: String, builtin: Boolean, trusted: Boolean): DeviceSource {
        require(raw.length <= MAX_RULE_BYTES && raw.toByteArray().size <= MAX_RULE_BYTES) { "Source exceeds 64 KiB" }
        checkRuleJsonDepth(raw)
        val rule = JSONObject(raw)
        require(rule.getString("id") == id && idPattern.matches(id)) { "Invalid source id: $id" }
        return DeviceSource(id, rule, validateSourceRule(rule), builtin, trusted)
    }

    // Upgrade only byte-identical copies of the original packaged rules. In particular
    // never grant a cloud-supplied parser browser access just because its id matches.
    private val previousBundles = setOf(
        "98eecb97618cf0cd3fd8cb0fe8f78e01458ce2af0bacbd06083c7593282fd44b",
        "d5946711b9318a395554996b2b3f564591e7a74f714f36410556a1ecbfee22c8",
        "77d426a1f5f38bad0fd9f45116da97c94521ec92d524debabdfd993487e95645",
        "47d29b92d0b952560d1072100260e3099c282e589537b80dec16f8ae9c73e919",
        "e4067f1d817ceaef31cd86a2edea72e3c07893b48d32ac185b3e7b9aa0ec3482",
    )
    fun effectiveRule(id: String, raw: String): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return if (hash in previousBundles && JSONObject(raw).getString("id") == id) bundledFiles.getValue(id) else raw
    }

    private fun snapshot(builtin: Map<String, String>, custom: Map<String, String>): Snapshot {
        require(builtin.keys.all(originals::containsKey) && custom.keys.none(originals::containsKey))
        require(custom.size <= MAX_CUSTOM) { "Too many custom sources" }
        val entries = originals.map { (id, original) ->
            val raw = builtin[id]
            if (raw == null || raw == bundledFiles[id]) original
            else {
                val effective = effectiveRule(id, raw)
                val override = readRule(effective, id, builtin = true, trusted = false)
                if (equivalentJson(original.rule, override.rule)) original
                else {
                    val comparison = JSONObject(effective).apply { put("test", original.rule.optJSONObject("test")) }
                    if (equivalentJson(original.rule, comparison)) readRule(effective, id, builtin = true, trusted = true)
                    else override
                }
            }
        } + custom.toSortedMap().map { (id, raw) -> readRule(raw, id, builtin = false, trusted = false) }
        return Snapshot(builtin.toMap(), custom.toMap(), entries)
    }

    private fun current(context: Context, owner: String): Snapshot {
        if (cachedOwner == owner) cached?.let { return it }
        val json = try {
            JSONObject(file(context, owner).readFully().decodeToString())
        } catch (_: FileNotFoundException) { JSONObject() }
        fun files(key: String) = json.optJSONObject(key)?.let { group ->
            group.keys().asSequence().associateWith(group::getString)
        }.orEmpty()
        val timestamps = json.optJSONObject("changedAt")
        val dates = timestamps?.keys()?.asSequence()?.associateWith { timestamps.optLong(it) }.orEmpty()
        return snapshot(files("builtin"), files("custom")).copy(changedAt = dates, testBases = files("testBases")).also { cachedOwner = owner; cached = it }
    }

    @Synchronized fun entries(context: Context): List<DeviceSource> =
        owner(context)?.let { current(context, it).entries } ?: originals.values.toList()

    @Synchronized fun changedAt(context: Context, owner: String, id: String) =
        current(context, owner).changedAt[id]?.takeIf { it > 0L }

    @Synchronized fun localBuiltin(context: Context, owner: String): Map<String, String> = current(context, owner).builtin

    @Synchronized fun localCustom(context: Context, owner: String): Map<String, String> = current(context, owner).custom

    @Synchronized fun pendingTests(context: Context, owner: String) = current(context, owner).testBases

    @Synchronized fun resetLocal(context: Context, owner: String, id: String) {
        val prior = current(context, owner)
        applyCloud(context, owner, prior.builtin + (id to bundledFiles.getValue(id)), prior.custom, prior.testBases - id)
    }

    @Synchronized fun saveTest(context: Context, owner: String, source: DeviceSource, test: SourceTest?) {
        check(owner(context) == owner)
        val prior = current(context, owner)
        check(equivalentJson(prior.entries.first { it.id == source.id }.rule, source.rule))
        val updated = JSONObject(source.rule.toString()).apply { put("test", test?.json()) }
        val raw = updated.toString()
        if (source.builtin) {
            val bases = prior.testBases.toMutableMap()
            bases.putIfAbsent(source.id, testFingerprint(source.rule))
            applyCloud(context, owner, prior.builtin + (source.id to raw), prior.custom, bases)
        } else applyCloud(context, owner, prior.builtin, prior.custom + (source.id to raw))
    }

    fun testFingerprint(rule: JSONObject) = sourceDigest(rule.optJSONObject("test")?.let {
        com.snaix.pikpak.sync.canonicalJson(it)
    }.orEmpty())

    @Synchronized fun applyCloud(context: Context, owner: String, builtin: Map<String, String>, custom: Map<String, String>,
        testBases: Map<String, String> = pendingTests(context, owner)) {
        val prior = current(context, owner)
        if (prior.builtin == builtin && prior.custom == custom && prior.testBases == testBases) return
        val now = System.currentTimeMillis()
        val dates = (builtin + custom).mapValues { (id, raw) ->
            if ((prior.custom[id] ?: prior.builtin[id]) == raw) prior.changedAt[id] ?: 0L else now
        }
        val next = snapshot(builtin, custom).copy(changedAt = dates, testBases = testBases)
        val value = JSONObject().put("testBases", JSONObject(testBases)).put("changedAt", JSONObject(dates)).put("builtin", JSONObject(builtin)).put("custom", JSONObject(custom))
        val storage = file(context, owner)
        val output = storage.startWrite()
        try {
            output.write(value.toString().toByteArray())
            storage.finishWrite(output)
        } catch (e: Exception) { storage.failWrite(output); throw e }
        cachedOwner = owner
        cached = next
        if (owner(context) == owner) {
            changed.value++
            MetaTubeConfigStore.invalidateMetadata()
        }
    }

    @Synchronized fun importRule(context: Context, raw: String, expectedOwner: String? = null): DeviceSource {
        val owner = requireNotNull(owner(context)) { "Sign in to import sources" }
        check(expectedOwner == null || owner == expectedOwner) { "Account changed" }
        require(raw.length <= MAX_RULE_BYTES) { "Source exceeds 64 KiB" }
        checkRuleJsonDepth(raw)
        val id = JSONObject(raw).getString("id")
        require(id !in originals) { "This id belongs to a built-in source" }
        val rule = readRule(raw, id, builtin = false, trusted = false)
        val prior = current(context, owner)
        applyCloud(context, owner, prior.builtin, prior.custom + (id to raw))
        return rule
    }

    @Synchronized fun remove(context: Context, source: DeviceSource, expectedOwner: String? = null) {
        val owner = requireNotNull(owner(context))
        check(expectedOwner == null || owner == expectedOwner) { "Account changed" }
        require(!source.builtin)
        val prior = current(context, owner)
        applyCloud(context, owner, prior.builtin, prior.custom - source.id)
        preferences(context, owner).edit().apply {
            for (suffix in listOf("", "_host", "_prompt", "_trustedHost", "_browser", "_shown")) remove(source.key + suffix)
        }.apply()
    }

    @Synchronized fun forget(context: Context, owner: String) {
        val storage = file(context, owner)
        storage.delete()
        storage.baseFile.parentFile?.delete()
        context.deleteSharedPreferences("metadata-sites-${digestKey(owner)}")
        if (cachedOwner == owner) {
            cachedOwner = null
            cached = null
        }
    }

    @Synchronized fun accountChanged() { changed.value++ }

    fun preferences(context: Context): SharedPreferences = owner(context)?.let { preferences(context, it) }
        ?: context.getSharedPreferences("metadata-sources-signed-out", Context.MODE_PRIVATE)

    @Synchronized fun preferences(context: Context, owner: String): SharedPreferences {
        val prefs = context.getSharedPreferences("metadata-sites-${digestKey(owner)}", Context.MODE_PRIVATE)
        if (!prefs.contains("initialized")) {
            val legacy = context.appearancePreferences()
            val edit = prefs.edit()
            // v0.1.13 used one set of preferences. Migrate them to the first active account only.
            if (!legacy.contains("metadata_sites_migrated") && owner(context) == owner) {
                for ((key, value) in legacy.all) {
                    if (key !in SourcePreferences.legacyKeys) continue
                    when (value) {
                        is String -> edit.putString(key, value)
                        is Boolean -> edit.putBoolean(key, value)
                    }
                }
                for (source in originals.values) legacy.getString(source.key + "_host", null)?.let {
                    edit.putString(source.key + "_trustedHost", it)
                }
                check(edit.putBoolean("initialized", true).commit())
                check(legacy.edit().putBoolean("metadata_sites_migrated", true).commit())
            } else check(edit.putBoolean("initialized", true).commit())
        }
        return prefs
    }

    @Synchronized fun settings(context: Context, owner: String): JSONObject =
        SourcePreferences.export(preferences(context, owner), current(context, owner).entries)

    @Synchronized fun applySettings(context: Context, owner: String, json: JSONObject) {
        val prefs = preferences(context, owner)
        val entries = current(context, owner).entries
        if (SourcePreferences.restore(prefs, entries, json) && owner(context) == owner) {
            changed.value++
            MetaTubeConfigStore.invalidateMetadata()
        }
    }
}

internal fun equivalentJson(left: Any?, right: Any?): Boolean = when {
    left is JSONObject && right is JSONObject -> {
        val keys = left.keys().asSequence().toSet()
        keys == right.keys().asSequence().toSet() && keys.all { equivalentJson(left.get(it), right.get(it)) }
    }
    left is JSONArray && right is JSONArray ->
        left.length() == right.length() && (0 until left.length()).all { equivalentJson(left.get(it), right.get(it)) }
    else -> left == right
}
