package com.snaix.pikpak.drive

import com.snaix.pikpak.cloud.cloudInstant
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import org.json.JSONObject

internal fun normalizeDuplicateGcid(value: String): String? =
    value.takeIf { it.length == 40 && it.any { char -> char != '0' } && it.all { char ->
        char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F'
    } }?.uppercase(java.util.Locale.ROOT)

internal data class DuplicateKey(val gcid: String, val size: ULong) {
    init { require(normalizeDuplicateGcid(gcid) == gcid) }

    fun json() = JSONObject().put("gcid", gcid).put("size", size.toString())

    companion object {
        fun from(row: JSONObject) = DuplicateKey(row.getString("gcid"), row.getString("size").toULong())
    }
}

internal data class DuplicateGroup(val key: DuplicateKey, val count: Int)

internal data class DuplicateMember(
    val id: String,
    val parent: String,
    val name: String,
    val path: String,
    val size: ULong,
    val modified: String,
    val gcid: String?,
    val reason: String?,
) {
    fun reviewed(key: DuplicateKey): BatchItem {
        check(gcid == key.gcid && size == key.size && reason == null)
        return BatchItem(id, false, BatchPosition(parent, name),
            BatchRevision(size.toString(), checkNotNull(modified.cloudInstant()).toString()), gcid, path)
    }

    companion object {
        fun from(row: JSONObject) = DuplicateMember(row.getString("id"), row.getString("parent"),
            row.getString("name"), row.getString("path"), row.getString("size").toULong(),
            row.getString("modified"), row.stringOrNull("gcid"), row.stringOrNull("reason"))
    }
}

internal data class DuplicateProgress(val snapshot: String, val candidates: Int, val remaining: Int) {
    companion object {
        fun from(row: JSONObject) = DuplicateProgress(row.getString("snapshot"), row.getInt("candidates"), row.getInt("remaining"))
    }
}

internal data class DuplicatePage(
    val groups: List<DuplicateGroup>,
    val files: List<DuplicateMember>,
    val total: Int,
    val next: Int?,
) {
    companion object {
        fun from(row: JSONObject) = DuplicatePage(
            row.getJSONArray("groups").objects().map { DuplicateGroup(DuplicateKey.from(it), it.getInt("count")) },
            row.getJSONArray("files").objects().map(DuplicateMember::from),
            row.getInt("total"), row.optInt("next", -1).takeIf { it >= 0 },
        )
    }
}
