package com.snaix.pikpak.library.metatube

import android.content.Context
import com.snaix.pikpak.sync.canonicalJson
import org.json.JSONObject

private const val TEST = "remote_test_"
private val serverId = Regex("[0-9a-f]{32}")

internal fun serverTestKey(server: MetaTubeConnection) = TEST + sourceDigest(server.endpoint.toString())

internal class RemoteTests(private val context: Context, private val owner: String) {
    private val prefs get() = SourceCatalog.preferences(context, owner)

    fun localFields(): Map<String, String> = buildMap {
        for ((key, value) in prefs.all) if (key.startsWith(TEST)) {
            val id = key.removePrefix(TEST)
            if (serverId.matches(id)) put(SAMPLE + id, canonicalJson(SourceTest.parse(JSONObject(value as String)).json()))
        }
    }

    fun restore(fields: Map<String, String>): Boolean {
        val existing = localFields()
        val incoming = fields.filterKeys { it.startsWith(PREFIX) }
        if (existing == incoming) return false
        val edit = prefs.edit()
        for (key in (existing.keys + incoming.keys).filter { it.startsWith(SAMPLE) }) {
            edit.putString(TEST + key.removePrefix(SAMPLE), incoming[key])
        }
        check(edit.commit())
        return true
    }

    companion object {
        const val PREFIX = "provider.test."
        private const val SAMPLE = PREFIX

        fun document(fields: Map<String, String>, original: String?): String {
            val tests = JSONObject()
            for ((key, value) in fields) if (key.startsWith(SAMPLE)) tests.put(key.removePrefix(SAMPLE), JSONObject(value))
            // Preserve the legacy index for accounts that used an older APK.
            return (original?.let(::JSONObject) ?: JSONObject().put("schemaVersion", 1).put("files", JSONObject()))
                .put("remoteTests", tests).toString(2) + "\n"
        }

        fun parse(raw: String): Map<String, String> = buildMap {
            checkRuleJsonDepth(raw)
            val json = JSONObject(raw)
            require(json.getInt("schemaVersion") == 1)
            val tests = json.getJSONObject("remoteTests")
            require(tests.length() <= 64)
            for (id in tests.keys()) {
                require(serverId.matches(id))
                put(SAMPLE + id, canonicalJson(SourceTest.parse(tests.getJSONObject(id)).json()))
            }
        }
    }
}
