package com.snaix.pikpak.share

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.transfer.readAtomic
import com.snaix.pikpak.transfer.writeAtomic
import com.snaix.pikpak.workspace.ShareBrowser
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal data class FollowShareRoute(val source: ShareInput, val path: List<Folder>) {
    private val anchor = shareAnchor(source.link)
    val shareId = anchor.first()
    val key = digestKey(*(anchor + path.map(Folder::id)).toTypedArray())
}

private val sharePathPart = Regex("[A-Za-z0-9_-]{1,256}")

/** A host alias, fragment or updated access code cannot create a second watch on the same route. */
private fun shareAnchor(value: String): List<String> {
    if (sharePathPart.matches(value)) return listOf(value)
    require(isValidShareUrl(value))
    return Uri.parse(value).pathSegments.drop(1).also { path ->
        require(path.isNotEmpty() && path.size <= 24 && path.all(sharePathPart::matches))
    }
}

internal fun shareForFollow(source: ShareInput): ShareInput {
    val path = shareAnchor(source.link)
    val code = source.accessCode ?: Uri.parse(source.link).getQueryParameter("pass_code")
    require(code == null || code.length <= 128)
    return ShareInput(if (path.size == 1) path.single() else
        Uri.Builder().scheme("https").authority("mypikpak.com").appendPath("s").apply {
            path.forEach { appendPath(it) }
        }.build().toString(), code)
}

internal enum class FollowShareStatus { Waiting, Current, Unavailable, Incomplete }

internal data class FollowedShare(
    val route: FollowShareRoute,
    val revision: String = UUID.randomUUID().toString(),
    val seen: Set<String>? = null,
    val status: FollowShareStatus = FollowShareStatus.Waiting,
)

internal data class ShareFollowUpdate(val key: String, val revision: String, val count: Int)

/** Watch paths and optional access codes live only in per-account encrypted app storage. */
internal class FollowedShares(private val context: Context) {
    fun list(owner: String): List<FollowedShare> = synchronized(lock) { read(owner) }
    fun hasEntries(owner: String): Boolean = file(owner).isFile && list(owner).isNotEmpty()

    fun follow(owner: String, route: FollowShareRoute): Boolean = synchronized(lock) {
        val rows = read(owner)
        val prior = rows.firstOrNull { it.route.key == route.key }
        if (prior == null && rows.size >= LIMIT) return false
        val next = FollowedShare(route, seen = prior?.seen, status = FollowShareStatus.Waiting)
        write(owner, rows.filterNot { it.route.key == route.key } + next)
        true
    }

    fun remove(owner: String, key: String) = synchronized(lock) {
        val rows = read(owner)
        val remaining = rows.filterNot { it.route.key == key }
        if (remaining.size != rows.size) write(owner, remaining)
    }

    fun apply(owner: String, expected: FollowedShare, status: FollowShareStatus, snapshot: Set<String>?): ShareFollowUpdate? =
        synchronized(lock) {
            val rows = read(owner)
            val current = rows.firstOrNull { it.route.key == expected.route.key && it.revision == expected.revision }
                ?: return null
            val seen = current.seen
            val combined = snapshot?.let { seen.orEmpty() + it }
            val updated = if (combined != null && combined.size <= HISTORY_LIMIT) current.copy(seen = combined, status = status)
                else current.copy(status = if (combined == null) status else FollowShareStatus.Incomplete)
            if (updated != current) write(owner, rows.map { if (it == current) updated else it })
            if (updated.status != FollowShareStatus.Current || seen == null || snapshot == null) return null
            val otherScopes = rows.filter { it != current && it.route.shareId == current.route.shareId }
            val count = snapshot.count { id -> id !in seen && otherScopes.none { id in it.seen.orEmpty() } }
            ShareFollowUpdate(current.route.key, current.revision, count).takeIf { count > 0 }
        }

    fun clear(owner: String) = synchronized(lock) {
        if (!file(owner).exists()) return@synchronized
        AtomicFile(file(owner)).delete()
        keys().deleteEntry(alias(owner))
    }

    private fun file(owner: String) = File(context.noBackupFilesDir, "share-follow-${digestKey(owner)}.json")
    private fun alias(owner: String) = "${context.packageName}.share-follow.${digestKey(owner)}"
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun read(owner: String): List<FollowedShare> {
        val record = readAtomic(file(owner)) ?: return emptyList()
        val key = checkNotNull(keys().getKey(alias(owner), null) as? SecretKey)
        val iv = Base64.decode(record.getString("iv"), Base64.NO_WRAP)
        val ciphertext = Base64.decode(record.getString("data"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(owner.encodeToByteArray())
        val plain = cipher.doFinal(ciphertext)
        try {
            return JSONArray(plain.decodeToString()).objects().map { row ->
                val path = row.getJSONArray("path").objects().map { Folder(it.getString("id"), it.getString("name")) }
                val input = ShareInput(row.getString("link"), row.stringOrNull("code"))
                val seen = row.optJSONArray("seen")?.let { values ->
                    List(values.length(), values::getString).toSet()
                }
                FollowedShare(FollowShareRoute(input, path), row.getString("revision"), seen,
                    FollowShareStatus.valueOf(row.getString("status")))
            }
        } finally { plain.fill(0) }
    }

    private fun write(owner: String, rows: List<FollowedShare>) {
        if (rows.isEmpty()) {
            clear(owner)
            return
        }
        val name = alias(owner)
        val key = keys().getKey(name, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        val plain = JSONArray(rows.map { item ->
            JSONObject().put("link", item.route.source.link).put("code", item.route.source.accessCode)
                .put("revision", item.revision).put("status", item.status.name)
                .put("path", JSONArray(item.route.path.map { JSONObject().put("id", it.id).put("name", it.name) }))
                .put("seen", item.seen?.let(::JSONArray))
        }).toString().encodeToByteArray()
        try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(owner.encodeToByteArray())
            writeAtomic(file(owner), JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .put("data", Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP)))
        } finally { plain.fill(0) }
    }

    private companion object {
        const val LIMIT = 12
        const val HISTORY_LIMIT = 20_000
        const val CIPHER = "AES/GCM/NoPadding"
        val lock = Any()
    }
}

internal class FollowShareUnavailable : Exception()
internal class FollowShareIncomplete : Exception()

internal data class CheckedSharePath(
    val browser: ShareBrowser,
    val levels: List<Pair<Folder?, List<CloudFile>>>,
) {
    val files: List<CloudFile> get() = levels.last().second
}

/** Reopen the original anchor, then check each relative folder against its live parent. */
internal suspend fun readFollowSharePath(route: FollowShareRoute, call: suspend (String, List<Pair<String, Any?>>) -> Any?): CheckedSharePath {
    val opened = call("share_open", listOf("url" to route.source.link, "code" to route.source.accessCode.orEmpty())) as? JSONObject
        ?: throw FollowShareIncomplete()
    val handle = opened.stringOrNull("share") ?: throw FollowShareIncomplete()
    val sameAnchor = runCatching { shareAnchor(handle) == shareAnchor(route.source.link) }.getOrDefault(false)
    if (!sameAnchor || !opened.has("token") || opened.isNull("token") || opened.optBoolean("partial") ||
        opened.optBoolean("truncated") || opened.stringOrNull("next_page_token") != null) throw FollowShareIncomplete()
    val browser = ShareBrowser(handle, opened.getString("token"), route.source)
    var files = shareListing(opened.optJSONArray("files"))
    val levels = mutableListOf<Pair<Folder?, List<CloudFile>>>(null to files)
    for (saved in route.path) {
        val current = files.singleOrNull { it.id == saved.id && it.folder } ?: throw FollowShareUnavailable()
        files = followShareFolder(browser, saved.id, call)
        levels.add(Folder(saved.id, current.name) to files)
    }
    return CheckedSharePath(browser, levels)
}

internal suspend fun snapshotFollowShare(route: FollowShareRoute, call: suspend (String, List<Pair<String, Any?>>) -> Any?): Set<String> {
    val checked = readFollowSharePath(route, call)
    val seenFoldersAndFiles = route.path.map(Folder::id).toMutableSet()
    val files = mutableSetOf<String>()
    val folders = ArrayDeque<String>()
    var count = 0
    var folderCount = 0
    fun visit(entries: List<CloudFile>) {
        if (++folderCount > 96 || count + entries.size > 5_000) throw FollowShareIncomplete()
        count += entries.size
        entries.forEach {
            if (!seenFoldersAndFiles.add(it.id)) throw FollowShareIncomplete()
            if (it.folder) folders.addLast(it.id) else files.add(it.id)
        }
    }
    visit(checked.files)
    while (folders.isNotEmpty()) visit(followShareFolder(checked.browser, folders.removeFirst(), call))
    return files
}

private suspend fun followShareFolder(browser: ShareBrowser, id: String, call: suspend (String, List<Pair<String, Any?>>) -> Any?) =
    shareListing(call("share_folder", listOf("share" to browser.id, "token" to browser.token, "parent" to id)) as? JSONArray)

private fun shareListing(rows: JSONArray?): List<CloudFile> {
    if (rows == null || rows.length() > 5_000) throw FollowShareIncomplete()
    val ids = mutableSetOf<String>()
    return List(rows.length()) { index ->
        val row = rows.optJSONObject(index) ?: throw FollowShareIncomplete()
        val id = row.stringOrNull("id") ?: throw FollowShareIncomplete()
        val kind = row.stringOrNull("kind").orEmpty().lowercase()
        if (!sharePathPart.matches(id) || !ids.add(id) ||
            (kind != "file" && kind != "folder" && kind != "drive#file" && kind != "drive#folder") ||
            row.stringOrNull("name") == null) throw FollowShareIncomplete()
        CloudFile.from(row)
    }
}
