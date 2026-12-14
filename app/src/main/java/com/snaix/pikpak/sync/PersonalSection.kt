package com.snaix.pikpak.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Apply each edit only if the underlying store still contains its observed value. */
internal data class PersonalEdit(val before: JSONObject?, val after: JSONObject?)
/** Cloud precedence applies only while a recovered row still has its observed value. */
internal data class PersonalRecovery(val refreshSnapshot: Boolean, val preferCloud: Map<String, JSONObject?> = emptyMap())

internal class PersonalSection(
    val directory: String,
    val name: String,
    val snapshot: () -> Map<String, JSONObject>,
    val validate: (String, JSONObject) -> Unit,
    val apply: (Map<String, PersonalEdit>) -> Unit,
    val recoverKeys: ((claims: Set<String>, previouslySynced: Set<String>) -> PersonalRecovery)? = null,
)

internal object PersonalChanges {
    private val revisions = MutableStateFlow<Map<String, Map<String, Long>>>(emptyMap())
    val changes = revisions.asStateFlow()

    fun notify(owner: String, path: String) {
        revisions.update { current ->
            val paths = current[owner].orEmpty()
            current + (owner to (paths + (path to ((paths[path] ?: 0L) + 1))))
        }
    }
}

internal fun sameRecord(a: JSONObject?, b: JSONObject?): Boolean =
    a === b || (a != null && b != null && canonicalJson(a) == canonicalJson(b))

internal fun canonicalJson(value: Any): String = when (value) {
    is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
        JSONObject.quote(it) + ":" + canonicalJson(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.get(it)) }
    is String -> JSONObject.quote(value)
    is Boolean -> value.toString()
    is Number -> JSONObject.numberToString(value)
    else -> {
        require(value == JSONObject.NULL)
        "null"
    }
}
