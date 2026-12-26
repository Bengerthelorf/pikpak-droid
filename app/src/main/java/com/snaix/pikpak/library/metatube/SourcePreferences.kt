package com.snaix.pikpak.library.metatube

import android.content.SharedPreferences
import com.snaix.pikpak.library.metadata.METATUBE_LIBRARY_CONCURRENCY
import com.snaix.pikpak.library.metadata.METATUBE_LIBRARY_DEFAULT_LOOKUPS
import com.snaix.pikpak.library.metadata.metaTubeLibraryConcurrencyOptions
import com.snaix.pikpak.settings.siteAddress
import org.json.JSONArray
import org.json.JSONObject

/** Only fields written here can leave the device. Session and trust decisions stay local. */
internal object SourcePreferences {
    const val DEVICE = "metadata_on_device"
    const val PARALLEL = "metadata_parallel_sites"
    const val ORDER = "metadata_device_order"

    val legacyKeys by lazy {
        buildSet {
            addAll(listOf(DEVICE, PARALLEL, ORDER, METATUBE_LIBRARY_CONCURRENCY))
            for (source in listOf(DeviceSource.Jav321, DeviceSource.JavBus, DeviceSource.MissAv)) {
                for (suffix in listOf("", "_host", "_prompt", "_browser", "_shown")) add(source.key + suffix)
            }
        }
    }

    fun order(prefs: SharedPreferences, sources: List<DeviceSource>): List<DeviceSource> {
        val byKey = sources.associateBy { it.key }
        val saved = prefs.getString(ORDER, "").orEmpty().split(',').mapNotNull(byKey::get)
        return (saved + sources.sortedBy { it.compiledRule?.priority ?: Int.MAX_VALUE }).distinct()
    }

    fun export(prefs: SharedPreferences, sources: List<DeviceSource>): JSONObject {
        val onDevice = prefs.getBoolean(DEVICE, false)
        val sites = JSONObject()
        var selected = false
        for (source in sources) {
            val enabled = prefs.getBoolean(source.key, onDevice && source == DeviceSource.Jav321)
            selected = selected || enabled
            val site = JSONObject().put("enabled", enabled)
            prefs.getString(source.key + "_host", null)?.let { site.put("address", it) }
            if (source.builtin) site.put("openVerification", prefs.getBoolean(source.key + "_prompt", true))
            sites.put(source.id, site)
        }
        val concurrency = prefs.getString(METATUBE_LIBRARY_CONCURRENCY, null)?.toIntOrNull()
        return JSONObject().put("schemaVersion", 1)
            .put("deviceEnabled", onDevice && selected)
            .put("parallelSites", prefs.getBoolean(PARALLEL, false))
            .put("concurrency", concurrency ?: METATUBE_LIBRARY_DEFAULT_LOOKUPS)
            .put("sourceOrder", JSONArray(order(prefs, sources).map { it.id }))
            .put("sites", sites)
    }

    fun restore(prefs: SharedPreferences, sources: List<DeviceSource>, json: JSONObject): Boolean {
        if (equivalentJson(json, export(prefs, sources))) return false
        require(json.getInt("schemaVersion") == 1)
        val concurrency = json.getInt("concurrency")
        require(concurrency in metaTubeLibraryConcurrencyOptions)
        val byId = sources.associateBy { it.id }
        val order = json.getJSONArray("sourceOrder").let { array ->
            (0 until array.length()).mapNotNull { byId[array.getString(it)] }
        }
        require(order.size == order.distinct().size)
        val sites = json.getJSONObject("sites")
        val edit = prefs.edit()
        var selected = false
        for (source in sources) {
            val site = sites.optJSONObject(source.id)
            val enabled = site?.getBoolean("enabled") ?: false
            selected = selected || enabled
            edit.putBoolean(source.key, enabled)
            val address = site?.optString("address")?.takeIf(String::isNotEmpty)
            require(address == null || siteAddress(source, address) != null) { "Invalid address for ${source.id}" }
            edit.putString(source.key + "_host", address?.let { siteAddress(source, it) })
            if (source.builtin) edit.putBoolean(source.key + "_prompt", site?.optBoolean("openVerification", true) ?: true)
        }
        // Go selections belong to this device. An empty remote ruleset must not silently
        // select a JSON site, and a restored preference cannot turn dormant Go access on.
        val hasNative = !prefs.getStringSet(NativeMetaTube.MOVIES, emptySet()).isNullOrEmpty()
        val localEnabled = prefs.getBoolean(DEVICE, false)
        val deviceEnabled = when {
            !selected -> hasNative && localEnabled
            hasNative && !localEnabled -> false
            else -> json.getBoolean("deviceEnabled")
        }
        edit.putBoolean(DEVICE, deviceEnabled)
            .putBoolean(PARALLEL, json.getBoolean("parallelSites"))
            .putString(ORDER, (order + sources).distinct().joinToString(",") { it.key })
            .putString(METATUBE_LIBRARY_CONCURRENCY, concurrency.toString())
        check(edit.commit())
        return true
    }
}
