package com.snaix.pikpak.library.metatube

import com.snaix.pikpak.sync.canonicalJson
import android.content.Context
import com.snaix.pikpak.sync.SyncAccess
import com.snaix.pikpak.library.metadata.metaTubeLibraryConcurrencyOptions
import java.io.File
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private val sourceId = Regex("[a-z][a-z0-9_-]{0,31}")
private val topSettings = setOf("schemaVersion", "deviceEnabled", "parallelSites", "concurrency", "sourceOrder")
private val siteSettings = setOf("enabled", "address", "openVerification")
private const val CUSTOM = "custom."
private const val SETTINGS = "settings."
private const val PROVIDER = RemoteTests.PREFIX

private fun jsonValue(encoded: String): Any = JSONArray("[$encoded]").get(0)

private fun settingsFields(json: JSONObject): Map<String, String> = buildMap {
    require(json.getInt("schemaVersion") == 1) { "Unsupported source settings version" }
    val concurrency = json.get("concurrency") as? Int ?: throw IllegalArgumentException("Invalid concurrency")
    require(concurrency in metaTubeLibraryConcurrencyOptions)
    require(json.get("deviceEnabled") is Boolean && json.get("parallelSites") is Boolean)
    val order = json.getJSONArray("sourceOrder")
    val ids = (0 until order.length()).map { order.getString(it) }
    require(ids.all(sourceId::matches) && ids.distinct().size == ids.size)
    for (key in topSettings) put(SETTINGS + key, canonicalJson(json.get(key)))
    val sites = json.getJSONObject("sites")
    for (id in sites.keys()) {
        if (!sourceId.matches(id)) continue
        val site = sites.getJSONObject(id)
        require(site.get("enabled") is Boolean && (!site.has("openVerification") || site.get("openVerification") is Boolean))
        if (site.has("address")) {
            val address = site.get("address") as? String ?: throw IllegalArgumentException("Invalid source address")
            val uri = java.net.URI("https://" + address.removePrefix("https://"))
            require(uri.rawAuthority == uri.host && uri.host != null && publicRuleHost(uri.host) &&
                uri.rawQuery == null && uri.rawFragment == null && safeRulePath(uri.rawPath))
        }
        for (key in siteSettings) if (site.has(key)) put("${SETTINGS}sites.$id.$key", canonicalJson(site.get(key)))
    }
}

private fun settingsJson(fields: Map<String, String>): JSONObject {
    val sites = JSONObject()
    val result = JSONObject().put("sites", sites)
    for ((field, value) in fields) {
        if (!field.startsWith(SETTINGS)) continue
        val path = field.removePrefix(SETTINGS).split('.')
        if (path.size == 1) {
            result.put(path.single(), jsonValue(value))
        } else {
            val id = path[1]
            val site = sites.optJSONObject(id) ?: JSONObject().also { sites.put(id, it) }
            site.put(path[2], jsonValue(value))
        }
    }
    return result
}

private fun hashes(fields: Map<String, String>) = fields.mapValues { sourceDigest(it.value) }
private fun Map<String, String>.toJson() = JSONObject(this).toString()
private fun String.toFields(): Map<String, String> = JSONObject(this).let { json ->
    json.keys().asSequence().associateWith(json::getString)
}

private fun document(body: String): JSONObject {
    checkRuleJsonDepth(body)
    return JSONObject(body)
}

/** The blocking account-scoped reconciliation used by both manual and automatic sync. */
internal class MetadataSourceSync(private val context: Context, private val owner: String) {
    private val directory = File(context.cacheDir, "metadata-source-sync/" + sourceDigest(owner))
    private val remoteTests = RemoteTests(context, owner)
    private val ledger = context.getSharedPreferences("secure-source-sync-" + sourceDigest(owner), Context.MODE_PRIVATE)

    private fun localFields(): Map<String, String> = buildMap {
        SourceCatalog.localCustom(context, owner).forEach { (id, rule) ->
            put(CUSTOM + id, canonicalJson(document(rule)))
        }
        putAll(settingsFields(SourceCatalog.settings(context, owner)))
        putAll(remoteTests.localFields())
    }

    fun resetSyncState() {
        directory.deleteRecursively()
        check(ledger.edit().clear().commit())
    }

    fun forget() {
        resetSyncState()
        SourceCatalog.forget(context, owner)
    }

    fun rememberInitialSettings() {
        if (!ledger.contains("initial") && !ledger.contains("local")) {
            val initial = synchronized(SourceCatalog) { hashes(localFields()).toJson() }
            check(ledger.edit().putString("initial", initial).commit())
        }
    }

    fun hasLocalChanges(): Boolean {
        if (SourceCatalog.pendingTests(context, owner).isNotEmpty()) return true
        val previous = ledger.getString("local", null) ?: return true
        return synchronized(SourceCatalog) { hashes(localFields()) != previous.toFields() }
    }

    fun sync(api: SyncAccess, reset: String? = null, guard: (() -> Unit) -> Unit = { it() }) {
        rememberInitialSettings()
        val before = synchronized(SourceCatalog) { localFields() }
        val previousLocal = ledger.getString("local", null)?.toFields()
        val previousRemote = ledger.getString("remote", null)?.toFields().orEmpty()
        val initial = ledger.getString("initial", null)?.toFields().orEmpty()
        val drive = SourceSyncDrive(api, directory)
        val root = drive.folder(drive.root, "media-library")
        val sourceFolder = drive.folder(root, "sources")
        val builtins = drive.folder(sourceFolder, "builtin")
        val custom = drive.folder(sourceFolder, "custom")
        val settings = drive.folder(root, "settings")
        val history by lazy { drive.folder(root, ".history") }
        val problems = mutableListOf<String>()
        val blockedCustom = mutableSetOf<String>()
        fun <T> readSafely(path: String, action: () -> T): T? = try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            problems.add("$path (${error.message.orEmpty().take(120)})")
            null
        }
        fun validated(id: String, raw: String) {
            require(raw.toByteArray(Charsets.UTF_8).size <= SourceCatalog.MAX_RULE_BYTES)
            val rule = document(raw)
            require(rule.getString("id") == id) { "Source id and filename differ" }
            validateSourceRule(rule)
        }
        val packaged = SourceCatalog.bundled(context)
        val customDocs = SourceSyncDocuments(drive, custom, { drive.folder(history, "custom") },
            { id -> sourceId.matches(id) && id !in packaged }, ::validated) { problems.add("custom/$it") }
        val settingsDocs = SourceSyncDocuments(drive, settings, { drive.folder(history, "settings") },
            { it == "metadata" }, { _, raw -> settingsFields(document(raw)) }) { problems.add("settings/$it") }
        val providerDocs = SourceSyncDocuments(drive, settings, { drive.folder(history, "settings") },
            { it == "providers" }, { _, raw -> RemoteTests.parse(raw) }) { problems.add("settings/$it") }
        val builtinDocs = SourceSyncDocuments(drive, builtins, { drive.folder(history, "builtin") },
            { it in packaged }, ::validated) { problems.add("builtin/$it") }
        builtinDocs.recover()
        if (reset != null) {
            val bundled = packaged.getValue(reset)
            builtinDocs.write(reset, builtinDocs.fetch(reset), bundled)
        }
        customDocs.recover()
        settingsDocs.recover()
        val (priorBuiltins, pending) = synchronized(SourceCatalog) {
            SourceCatalog.localBuiltin(context, owner) to SourceCatalog.pendingTests(context, owner)
        }
        val resolved = mutableSetOf<String>()
        val builtinRules = priorBuiltins.toMutableMap()
        for ((id, bundled) in packaged) {
            val raw = readSafely("builtin/$id.json") {
                val file = drive.file(builtins, "$id.json") ?: drive.create(builtins, "$id.json", priorBuiltins[id] ?: bundled)
                val original = drive.read(file)
                if (original != bundled && original != priorBuiltins[id]) validated(id, original)
                if (id !in pending || id == reset) original else {
                    val cloud = document(SourceCatalog.effectiveRule(id, original))
                    val proposed = document(priorBuiltins.getValue(id))
                    val cloudTest = SourceCatalog.testFingerprint(cloud)
                    when {
                        cloudTest == SourceCatalog.testFingerprint(proposed) -> original
                        cloudTest != pending[id] -> {
                            builtinDocs.rememberConflict(id, proposed.toString())
                            problems.add("builtin/$id.json")
                            original
                        }
                        else -> {
                            val updated = cloud.put("test", proposed.optJSONObject("test")).toString()
                            validated(id, updated)
                            builtinDocs.write(id, drive.document(file, original), updated)
                            updated
                        }
                    }
                }
            }
            if (raw != null) resolved += id
            if (raw != null) builtinRules[id] = raw
        }
        val remote = mutableMapOf<String, String>()
        val cloudCustom = mutableMapOf<String, SourceCloudDocument>()
        val known = before.keys.filter { it.startsWith(CUSTOM) }.map { it.removePrefix(CUSTOM) }.toSet()
        val cloudIds = customDocs.ids()
        val newIds = (cloudIds - known).sorted()
        val available = (SourceCatalog.MAX_CUSTOM - known.size).coerceAtLeast(0)
        if (newIds.size > available) problems.add("custom/ (limit of ${SourceCatalog.MAX_CUSTOM} sources)")
        for (id in (cloudIds intersect known) + newIds.take(available)) {
            val key = CUSTOM + id
            val rule = readSafely("custom/$id.json") {
                val file = checkNotNull(customDocs.read(id))
                require(file.body.toByteArray().size <= SourceCatalog.MAX_RULE_BYTES) { "Source exceeds 64 KiB" }
                val parsed = document(file.body)
                val compact = canonicalJson(parsed)
                if (compact != before[key]) validated(id, file.body)
                cloudCustom[key] = file
                compact
            }
            if (rule == null) {
                blockedCustom.add(key)
                before[key]?.let { remote[key] = it }
            } else remote[key] = rule
        }
        var metadata: SourceCloudDocument? = null
        var blockedSettings = readSafely("settings/metadata.json") {
            metadata = settingsDocs.read("metadata")
            metadata?.let { remote.putAll(settingsFields(document(it.body))) }
            true
        } != true
        if (blockedSettings) remote.putAll(before.filterKeys { it.startsWith(SETTINGS) })

        var providers: SourceCloudDocument? = null
        var blockedProviders = readSafely("settings/providers.json") {
            providerDocs.recover()
            providers = providerDocs.read("providers")
            providers?.let { remote.putAll(RemoteTests.parse(it.body)) }
            true
        } != true
        val localProviders = before.filterKeys { it.startsWith(PROVIDER) }
        if (blockedProviders) remote.putAll(localProviders)

        // Three-way merge at each source id and settings leaf. Keys edited only on the other
        // device are fetched. A same-key offline conflict retains the cloud value and saves
        // the local proposal in the account's history.
        val merged = remote.toMutableMap()
        var settingsConflict = false
        var providerConflict = false
        for (key in before.keys + previousLocal.orEmpty().keys + remote.keys) {
            if (key in blockedCustom || blockedSettings && key.startsWith(SETTINGS) ||
                blockedProviders && key.startsWith(PROVIDER)) continue
            val local = before[key]
            val current = remote[key]
            if (local == current) continue
            val localHash = local?.let(::sourceDigest)
            val changedLocally = if (previousLocal != null) previousLocal[key] != localHash else initial[key] != localHash
            val source = key.startsWith(CUSTOM) || key.startsWith(PROVIDER)
            val newSource = source && local != null && key !in previousLocal.orEmpty() && current == null
            val conflictingImport = (previousLocal == null || key.startsWith(PROVIDER) && key !in previousLocal) && source && local != null && current != null
            if (metadata == null && key.startsWith(SETTINGS) || providers == null && key.startsWith(PROVIDER) || newSource) {
                if (local != null) merged[key] = local
            } else if (conflictingImport || changedLocally) {
                if (conflictingImport || previousLocal != null && previousRemote[key] != current?.let(::sourceDigest)) {
                    if (key.startsWith(CUSTOM)) customDocs.rememberConflict(key.removePrefix(CUSTOM), local)
                    else if (key.startsWith(PROVIDER)) providerConflict = true
                    else settingsConflict = true
                } else {
                    if (local == null) merged.remove(key) else merged[key] = local
                }
            }
        }
        if (!blockedProviders) {
            blockedProviders = readSafely("settings/providers.json") {
                val next = merged.filterKeys { it.startsWith(PROVIDER) }
                if (providerConflict) {
                    providerDocs.rememberConflict("providers", RemoteTests.document(localProviders, null))
                    problems.add("settings/providers.json")
                }
                if (next != remote.filterKeys { it.startsWith(PROVIDER) }) {
                    val body = RemoteTests.document(next, providers?.body)
                    RemoteTests.parse(body)
                    providerDocs.write("providers", providers, body)
                }
                true
            } != true
        }
        if (settingsConflict) settingsDocs.rememberConflict("metadata", settingsJson(before).toString(2))
        for (key in (merged.keys + remote.keys).filter { it.startsWith(CUSTOM) }) {
            if (key !in blockedCustom && merged[key] != remote[key]) {
                val pretty = merged[key]?.let { JSONObject(it).toString(2) + "\n" }
                // A valid compact import may expand past the size limit when indented.
                val body = pretty?.takeIf { it.toByteArray().size <= SourceCatalog.MAX_RULE_BYTES } ?: merged[key]
                customDocs.write(key.removePrefix(CUSTOM), cloudCustom[key], body)
            }
        }
        val settingsChanged = merged.filterKeys { it.startsWith(SETTINGS) } != remote.filterKeys { it.startsWith(SETTINGS) }
        if (!blockedSettings && (metadata == null || settingsChanged)) {
            settingsDocs.write("metadata", metadata, settingsJson(merged).toString(2) + "\n")
        }

        // A settings edit or import may have finished during a slow cloud call. Apply unrelated
        // downloads now and retain that later local change for the following pass.
        guard {
            synchronized(SourceCatalog) {
                val latest = localFields()
                val changedDuringSync = (before.keys + latest.keys).filter { before[it] != latest[it] }
                val published = merged.toMutableMap()
                for (key in changedDuringSync) {
                    latest[key]?.let { published[key] = it } ?: published.remove(key)
                }
                val customRules = published.filterKeys { it.startsWith(CUSTOM) }.mapKeys { it.key.removePrefix(CUSTOM) }
                val bases = SourceCatalog.pendingTests(context, owner).toMutableMap()
                val latestBuiltins = SourceCatalog.localBuiltin(context, owner)
                for (id in bases.keys.toList()) {
                    if (latestBuiltins[id] != priorBuiltins[id]) {
                        if (id in resolved) bases[id] = SourceCatalog.testFingerprint(
                            document(SourceCatalog.effectiveRule(id, requireNotNull(builtinRules[id]))))
                        builtinRules[id] = latestBuiltins.getValue(id)
                    } else if (id in resolved) bases.remove(id)
                }
                SourceCatalog.applyCloud(context, owner, builtinRules, customRules, bases)
                if (!blockedSettings) {
                    blockedSettings = readSafely("settings/metadata.json") {
                        SourceCatalog.applySettings(context, owner, settingsJson(published))
                        true
                    } != true
                }
                if (!blockedProviders) {
                    blockedProviders = readSafely("settings/providers.json") {
                        if (remoteTests.restore(published)) SourceCatalog.accountChanged()
                        true
                    } != true
                }
                val localHashes = hashes(localFields()).toMutableMap()
                val remoteHashes = hashes(merged).toMutableMap()
                for (key in changedDuringSync) {
                    remoteHashes[key]?.let { localHashes[key] = it } ?: localHashes.remove(key)
                }
                val unavailable = blockedCustom + (localHashes.keys + remoteHashes.keys +
                    previousRemote.keys + previousLocal.orEmpty().keys).filter {
                    blockedSettings && it.startsWith(SETTINGS) || blockedProviders && it.startsWith(PROVIDER)
                }
                for (key in unavailable) {
                    previousRemote[key]?.let { remoteHashes[key] = it } ?: remoteHashes.remove(key)
                    (previousLocal ?: initial)[key]?.let { localHashes[key] = it } ?: localHashes.remove(key)
                }
                check(ledger.edit().putString("local", localHashes.toJson())
                    .putString("remote", remoteHashes.toJson()).remove("initial").commit())
            }
        }
        drive.pruneCache()
        check(problems.isEmpty()) { problems.joinToString("\n") }
    }
}

/** Rules and remote test samples have their own JSON schema and history subdirectories. */
internal fun validateArchivedSource(kind: String, id: String, body: String, builtins: Set<String>) {
    require(sourceId.matches(id))
    when (kind) {
        "settings" -> when (id) {
            "metadata" -> settingsFields(document(body))
            "providers" -> RemoteTests.parse(body)
            else -> error("Unknown source settings")
        }
        "builtin", "custom" -> {
            require((id in builtins) == (kind == "builtin"))
            require(body.toByteArray().size <= SourceCatalog.MAX_RULE_BYTES)
            val rule = document(body)
            require(rule.getString("id") == id)
            validateSourceRule(rule)
        }
        else -> error("Unknown source type")
    }
}
