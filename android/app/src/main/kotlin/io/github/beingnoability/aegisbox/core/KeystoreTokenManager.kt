package io.github.beingnoability.aegisbox.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Generates and persists a 256-bit shared authentication token protected strictly by Android Keystore
 * AES-256-GCM inside the app's private 0600 storage so aegisd can mutually authenticate across restarts.
 *
 * Security Invariants:
 * - NEVER silently downgrades to plaintext `PLAIN:` storage if Keystore fails.
 * - NEVER overwrites an existing `ctrl_token.enc` on transient Keystore errors (prevents locking out
 *   a running daemon!).
 * - Writes atomically via temp file + 0600 permissions + rename.
 */
class KeystoreTokenManager(private val context: Context) {
    private val keyAlias = "aegisbox_ctrl_token_key_v1"
    private val tokenFile = File(context.filesDir, "ctrl_token.enc")

    @Synchronized
    fun hasExistingToken(): Boolean = tokenFile.exists()

    @Synchronized
    fun wipeTokenAndKey() {
        runCatching { tokenFile.delete() }
        runCatching { File(context.filesDir, "ctrl_token.enc.tmp").delete() }
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(keyAlias)) {
                ks.deleteEntry(keyAlias)
            }
        }
    }

    @Synchronized
    fun getOrCreateToken(): String {
        if (tokenFile.exists()) {
            return loadExistingToken()
        }

        val raw = ByteArray(32)
        SecureRandom().nextBytes(raw)
        val hex = raw.joinToString("") { "%02x".format(it) }
        saveTokenEncrypted(hex)
        return hex
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private fun saveTokenEncrypted(token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val blob = ByteArray(1 + iv.size + ct.size)
        blob[0] = iv.size.toByte()
        System.arraycopy(iv, 0, blob, 1, iv.size)
        System.arraycopy(ct, 0, blob, 1 + iv.size, ct.size)

        val tmp = File(context.filesDir, "ctrl_token.enc.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(blob)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(tokenFile)) {
            tmp.delete()
            throw IOException("Failed to atomically install Keystore-encrypted ctrl_token.enc")
        }
    }

    private fun loadExistingToken(): String {
        val bytes = tokenFile.readBytes()
        if (bytes.size < 20) {
            throw IOException("Corrupt ctrl_token.enc (${bytes.size} bytes) — refusing to overwrite")
        }
        val ivLen = bytes[0].toInt() and 0xFF
        if (ivLen < 8 || 1 + ivLen >= bytes.size) {
            throw IOException("Invalid IV length $ivLen in ctrl_token.enc — refusing to overwrite")
        }
        val iv = bytes.copyOfRange(1, 1 + ivLen)
        val ct = bytes.copyOfRange(1 + ivLen, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(ct).toString(Charsets.UTF_8)
        if (plain.length != 64) {
            throw IOException("Decrypted token length mismatch (${plain.length})")
        }
        return plain
    }
}
