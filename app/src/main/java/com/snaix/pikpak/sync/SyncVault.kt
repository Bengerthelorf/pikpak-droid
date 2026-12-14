package com.snaix.pikpak.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.snaix.pikpak.cloud.Gateway
import com.snaix.pikpak.library.metatube.MetadataSourceSync
import com.snaix.pikpak.library.metatube.SourceSyncDrive
import com.snaix.pikpak.library.metatube.sourceDigest
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

internal const val SYNC_HEADER = "sync.json"
internal enum class BackupMode { Empty, Plain, Encrypted }
private const val TRANSFORM = "AES/GCM/NoPadding"
private const val ROUNDS = 600_000
internal const val VAULT_ROOT = ".pikpak-droid"
private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
private fun decode(text: String) = Base64.decode(text, Base64.NO_WRAP)

private fun encrypt(key: SecretKey, purpose: String, bytes: ByteArray): String {
    val cipher = Cipher.getInstance(TRANSFORM)
    cipher.init(Cipher.ENCRYPT_MODE, key)
    check(cipher.iv.size == 12)
    cipher.updateAAD(purpose.toByteArray())
    return encode(cipher.iv + cipher.doFinal(bytes))
}

private fun decrypt(key: SecretKey, purpose: String, text: String): ByteArray {
    val bytes = decode(text)
    require(bytes.size >= 28)
    val cipher = Cipher.getInstance(TRANSFORM)
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
    cipher.updateAAD(purpose.toByteArray())
    return cipher.doFinal(bytes, 12, bytes.size - 12)
}

private fun mac(key: SecretKey, data: String) = Mac.getInstance("HmacSHA256").run {
    init(key)
    doFinal(data.toByteArray())
}

internal class SyncAccess(val api: Gateway, val root: String, private val master: SecretKey?, scope: String = "sources") {
    private val key = master?.let { SecretKeySpec(mac(it, "encryption-v1/$scope"), "AES") }
    private val names = master?.let { SecretKeySpec(mac(it, "filenames-v1/$scope"), "HmacSHA256") }
    fun personal() = SyncAccess(api, root, master, "personal")
    fun credentials() = SyncAccess(api, root, master, "credentials")

    fun fingerprint(value: String) = sourceDigest(names?.let { encode(mac(it, value)) } ?: value)

    // Renames during commit and archival must preserve the document's identity.
    private fun purpose(name: String): String {
        val id = when {
            name.startsWith(".pending--") -> name.substringAfter("--").split("--").dropLast(3).joinToString("--")
            name.startsWith(".previous--") || name.startsWith("conflict--") ->
                name.substringAfter("--").substringBeforeLast("--")
            else -> name.removeSuffix(".json")
        }
        return "pikpak-sync-v1/$id"
    }
    fun seal(name: String, body: ByteArray) = if (key == null) body else JSONObject().put("version", 1)
        .put("ciphertext", encrypt(key, purpose(name), body)).toString().toByteArray()

    fun open(name: String, payload: String): String {
        if (key == null) return payload
        val json = JSONObject(payload)
        require(json.getInt("version") == 1)
        return decrypt(key, purpose(name), json.getString("ciphertext")).decodeToString(throwOnInvalidSequence = true)
    }
}

internal class SyncVault(private val context: Context, private val owner: String) {
    private val id = sourceDigest(owner)
    private val prefs = context.getSharedPreferences("sync-vault-$id", Context.MODE_PRIVATE)
    private val alias = "${context.packageName}.sync.$id"
    private val cache = File(context.cacheDir, "sync-header/$id")
    val encrypted get() = prefs.contains("wrapped")
    val unlocked get() = encrypted || prefs.getBoolean("plain", false)

    private fun deviceKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }

    fun lock() {
        check(prefs.edit().remove("wrapped").remove("plain").commit())
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    // Only root-level folders, never same-named files or prefix matches.
    fun backupFolders(api: Gateway): Map<String, String> =
        SourceSyncDrive(api, cache).files("").filter {
            it.folder && it.name == VAULT_ROOT
        }.associate { it.id.also { id -> require(id.isNotBlank()) } to it.name }

    private fun resetSyncState() {
        MetadataSourceSync(context, owner).resetSyncState()
        PersonalDataSync(context, owner).forget()
        File(context.cacheDir, "secure-server/$id").deleteRecursively()
        cache.deleteRecursively()
    }

    fun clearBackups(api: Gateway, confirmed: Map<String, String>) {
        require(confirmed.isNotEmpty() && backupFolders(api) == confirmed)
        // Stop background writes even if the server only processes part of the batch.
        lock()
        api.call("remove", "ids" to confirmed.keys.toList())
        check(backupFolders(api).isEmpty())
        resetSyncState()
        check(prefs.edit().clear().commit())
    }

    private fun passwordKey(password: CharArray, salt: ByteArray): SecretKey {
        require(salt.size == 16)
        val spec = PBEKeySpec(password, salt, ROUNDS, 256)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }

    private fun header(drive: SourceSyncDrive, root: String): String? {
        val files = drive.files(root).filter { it.name == SYNC_HEADER }
        require(files.size <= 1)
        return files.singleOrNull()?.let { drive.read(it, fresh = true) }
    }

    private fun mode(drive: SourceSyncDrive, root: String): BackupMode {
        val body = header(drive, root)
        if (body == null) {
            check(drive.files(root).none { it.name == "credentials" || it.name == "key.json" })
            check(prefs.getString("root", null) != root || !prefs.contains("header"))
            return if (drive.files(root).isEmpty()) BackupMode.Empty else BackupMode.Plain
        }
        val json = JSONObject(body)
        require(json.getInt("version") == 1)
        return if (json.has("key") && json.has("salt")) BackupMode.Encrypted
        else {
            require(json.getBoolean("encrypted") == false && !json.has("key") && !json.has("salt"))
            BackupMode.Plain
        }
    }

    fun mode(api: Gateway): BackupMode {
        val drive = SourceSyncDrive(api, cache, 4096)
        val root = drive.existingFolder("", VAULT_ROOT) ?: return BackupMode.Empty
        return mode(drive, root)
    }

    fun connectPlain(api: Gateway, expected: BackupMode) {
        check(!unlocked && expected != BackupMode.Encrypted)
        val drive = SourceSyncDrive(api, cache, 4096)
        val root = if (expected == BackupMode.Empty) drive.folder("", VAULT_ROOT)
            else checkNotNull(drive.existingFolder("", VAULT_ROOT))
        require(mode(drive, root) == expected)
        val body = header(drive, root) ?: JSONObject().put("version", 1).put("encrypted", false).toString().also {
            drive.create(root, SYNC_HEADER, it)
            drive.refresh(root)
            check(header(drive, root) == it)
        }
        if (root != prefs.getString("root", null)) resetSyncState()
        check(prefs.edit().putBoolean("plain", true).putString("root", root)
            .putString("header", sourceDigest(body)).commit())
    }

    fun unlock(api: Gateway, password: CharArray, create: Boolean) {
        val drive = SourceSyncDrive(api, cache, 4096)
        check(!unlocked)
        val root = if (create) drive.folder("", VAULT_ROOT) else checkNotNull(drive.existingFolder("", VAULT_ROOT))
        var existing = header(drive, root)
        val secret = if (create) {
            require(password.size >= 10 && existing == null && drive.files(root).isEmpty())
            val random = SecureRandom()
            val salt = ByteArray(16).also(random::nextBytes)
            val key = ByteArray(32).also(random::nextBytes)
            val wrapped = encrypt(passwordKey(password, salt), "sync-key-v1", key)
            val body = JSONObject().put("version", 1).put("salt", encode(salt)).put("key", wrapped).toString()
            drive.create(root, SYNC_HEADER, body)
            drive.refresh(root)
            check(header(drive, root) == body)
            existing = body
            key
        } else {
            val json = JSONObject(requireNotNull(existing))
            require(json.getInt("version") == 1)
            decrypt(passwordKey(password, decode(json.getString("salt"))), "sync-key-v1", json.getString("key"))
        }
        try {
            require(secret.size == 32)
            val digest = sourceDigest(requireNotNull(existing))
            if (create || (prefs.contains("header") && prefs.getString("header", null) != digest)) {
                resetSyncState()
            }
            val wrapped = encrypt(deviceKey(true), alias, secret)
            check(prefs.edit().putString("wrapped", wrapped)
                .putString("root", root).putString("header", digest).commit())
        } finally { secret.fill(0) }
    }

    fun access(api: Gateway): SyncAccess {
        check(unlocked)
        val drive = SourceSyncDrive(api, cache, 4096)
        val root = checkNotNull(drive.existingFolder("", VAULT_ROOT))
        check(root == prefs.getString("root", null) &&
            sourceDigest(checkNotNull(header(drive, root))) == prefs.getString("header", null))
        if (!encrypted) return SyncAccess(api, root, null)
        val wrapped = checkNotNull(prefs.getString("wrapped", null))
        val raw = decrypt(deviceKey(false), alias, wrapped)
        return try { SyncAccess(api, root, SecretKeySpec(raw, "HmacSHA256")) } finally { raw.fill(0) }
    }
}
