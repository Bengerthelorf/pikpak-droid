package com.snaix.pikpak.library.theporndb

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.settings.appearancePreferences
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow

private const val MAX_TOKEN_LENGTH = 4096

internal fun validThePornDbToken(token: String): Boolean =
    token.length in 1..MAX_TOKEN_LENGTH && token.all { it in '!'..'~' }

internal class ThePornDbConfigStore(context: Context) {
    private val settings = context.appearancePreferences()
    private val directory = File(context.noBackupFilesDir, "theporndb")
    private val file = AtomicFile(File(directory, "read-token"))
    private val alias = "${context.packageName}.theporndb.${digestKey(directory.absolutePath)}"

    val configured get() = file.baseFile.isFile
    val enabled get() = settings.getBoolean(ENABLED, true)
    val active get() = configured && enabled

    fun setEnabled(enabled: Boolean): Unit = synchronized(lock) {
        if (settings.getBoolean(ENABLED, true) != enabled) {
            check(settings.edit().putBoolean(ENABLED, enabled).commit())
            revision.value++
        }
    }

    fun readActive(): String? = synchronized(lock) { if (active) read() else null }

    fun read(): String? = synchronized(lock) {
        if (!configured) return@synchronized null
        val key = keys().getKey(alias, null) as? SecretKey ?: return@synchronized null
        val stored = file.readFully()
        check(stored.size in (IV_BYTES + TAG_BYTES + 1)..(IV_BYTES + TAG_BYTES + MAX_TOKEN_LENGTH))
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, stored, 0, IV_BYTES))
        val bytes = cipher.doFinal(stored, IV_BYTES, stored.size - IV_BYTES)
        try {
            bytes.decodeToString().takeIf(::validThePornDbToken)
        } finally {
            bytes.fill(0)
        }
    }

    fun save(token: String) = synchronized(lock) {
        require(validThePornDbToken(token))
        val key = keys().getKey(alias, null) as? SecretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, key) }
        check(cipher.iv.size == IV_BYTES)
        val bytes = token.encodeToByteArray()
        try {
            val output = file.startWrite()
            try {
                output.write(cipher.iv)
                output.write(cipher.doFinal(bytes))
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        } finally {
            bytes.fill(0)
        }
        revision.value++
    }

    fun clear() = synchronized(lock) {
        file.delete()
        check(!configured)
        revision.value++
        keys().deleteEntry(alias)
    }

    private fun keys() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    companion object {
        val revision = MutableStateFlow(0)
        private val lock = Any()
        private const val ENABLED = "metadata_theporndb_enabled"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16

        fun invalidateMetadata() = synchronized(lock) { revision.value++ }

        fun <T> withCurrentRevision(epoch: Int, action: () -> T): T? = synchronized(lock) {
            if (epoch == revision.value) action() else null
        }
    }
}
