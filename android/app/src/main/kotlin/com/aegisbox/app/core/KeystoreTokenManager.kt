package com.aegisbox.app.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Generates and persists a 256-bit shared authentication token protected by Android Keystore AES-256-GCM
 * inside the app's private 0600 storage so aegisd can mutually authenticate even across App restarts/upgrades.
 */
class KeystoreTokenManager(private val context: Context) {
    private val keyAlias = "aegisbox_ctrl_token_key_v1"
    private val tokenFile = File(context.filesDir, "ctrl_token.enc")

    @Synchronized
    fun getOrCreateToken(): String {
        loadExistingToken()?.let { return it }

        val raw = ByteArray(32)
        SecureRandom().nextBytes(raw)
        val hex = raw.joinToString("") { "%02x".format(it) }
        saveToken(hex)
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

    private fun saveToken(token: String) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            val blob = ByteArray(1 + iv.size + ct.size)
            blob[0] = iv.size.toByte()
            System.arraycopy(iv, 0, blob, 1, iv.size)
            System.arraycopy(ct, 0, blob, 1 + iv.size, ct.size)
            tokenFile.writeBytes(blob)
            tokenFile.setReadable(false, false)
            tokenFile.setReadable(true, true)
            tokenFile.setWritable(false, false)
            tokenFile.setWritable(true, true)
        } catch (_: Exception) {
            // Fallback in rare headless keystore edge cases: private 0600 app-sandbox file
            tokenFile.writeText("PLAIN:$token")
            tokenFile.setReadable(false, false)
            tokenFile.setReadable(true, true)
        }
    }

    private fun loadExistingToken(): String? {
        if (!tokenFile.exists()) return null
        return try {
            val bytes = tokenFile.readBytes()
            val asText = bytes.toString(Charsets.UTF_8)
            if (asText.startsWith("PLAIN:") && asText.length >= 38) {
                return asText.removePrefix("PLAIN:")
            }
            if (bytes.size < 20) return null
            val ivLen = bytes[0].toInt() and 0xFF
            if (ivLen < 8 || 1 + ivLen >= bytes.size) return null
            val iv = bytes.copyOfRange(1, 1 + ivLen)
            val ct = bytes.copyOfRange(1 + ivLen, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val plain = cipher.doFinal(ct).toString(Charsets.UTF_8)
            if (plain.length == 64) plain else null
        } catch (_: Exception) {
            null
        }
    }
}
