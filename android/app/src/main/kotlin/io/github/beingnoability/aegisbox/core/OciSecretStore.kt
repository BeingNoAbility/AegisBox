package io.github.beingnoability.aegisbox.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class RegistryCredSummary(
    val hostPort: String,
    val username: String,
)

/**
 * Hardware-backed `AndroidKeyStore AES-256-GCM` secret store (`0600`, zero plaintext downgrade)
 * inside `/data/user/0/<pkg>/files/vault/oci_secrets.enc` (automatically erased by `wipeAllVaultData`
 * and traceless uninstall).
 *
 * Stores:
 * 1. Encrypted OCI container secret `-e` values (`container_secrets[id][key]`), referenced only by
 *    key name in `oci_containers.json` so passwords/tokens never hit plaintext JSON or logs.
 * 2. Encrypted private OCI Registry credentials (`registry_creds["host:port"] = {user, secret}`),
 *    strictly bound to exact `(host, effectivePort)` and NEVER transmitted to third-party mirrors.
 */
class OciSecretStore(private val vault: VaultStore) : SecretVault {
    companion object {
        private const val KEY_ALIAS = "aegisbox_oci_secrets_key_v1"
        private const val FILE_NAME = "oci_secrets.enc"
        private val VALID_ENV_KEY_RE = Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$")

        private val SECRET_KEY_HINTS = listOf(
            "PASS", "SECRET", "TOKEN", "KEY", "PWD", "CRED", "AUTH", "PRIVATE",
        )

        fun isLikelySecretEnvKey(key: String): Boolean {
            val u = key.uppercase()
            return SECRET_KEY_HINTS.any { u.contains(it) }
        }

        fun isValidSecretEnvKey(key: String): Boolean = VALID_ENV_KEY_RE.matches(key)

        fun redactSecretForLog(value: String): String =
            if (value.isEmpty()) "<empty>" else "***REDACTED(${value.length})***"

        fun validateRegistryCredentialInputs(username: String, password: String): String {
            val u = username.trim()
            if (u.isEmpty() || password.isEmpty()) {
                throw IllegalArgumentException("Username and token/password must not be empty")
            }
            if (u.contains(':') || u.any { it < ' ' || it.code == 0x7F } ||
                password.any { it < ' ' || it.code == 0x7F }
            ) {
                throw IllegalArgumentException("Invalid control characters or ':' in username")
            }
            return u
        }

        fun resolveEnvWithSecretsFailClosed(
            cfg: OciContainerConfig,
            secretMap: Map<String, String>,
        ): List<String> {
            val missing = cfg.secretEnvKeys.filter { it !in secretMap }
            if (missing.isNotEmpty()) {
                throw IllegalStateException(
                    "Missing Keystore secret(s) for '${cfg.name}': ${missing.joinToString(", ")} (re-enter in Edit)"
                )
            }
            val plainFiltered = cfg.env.filterNot { entry ->
                entry.substringBefore('=') in secretMap
            }
            return plainFiltered + secretMap.map { (k, v) -> "$k=$v" }
        }

        fun normalizeHostPort(rawHost: String, defaultPort: Int = 443): String {
            val cleaned = rawHost.trim()
                .lowercase()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
            if (cleaned.isEmpty() || cleaned.startsWith(':') || cleaned.any {
                    it <= ' ' || it == '?' || it == '#' || it == '@' || it == '\\' || it.code == 0x7F
                }
            ) {
                throw IllegalArgumentException("Invalid registry host: '$rawHost'")
            }
            val normalizedHost = when (cleaned) {
                "docker.io", "index.docker.io" -> "registry-1.docker.io"
                else -> cleaned
            }
            val colon = normalizedHost.lastIndexOf(':')
            return if (colon > 0) {
                val h = normalizedHost.substring(0, colon)
                val p = normalizedHost.substring(colon + 1).toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid port in registry '$rawHost'")
                if (h.isEmpty() || p !in 1..65535) {
                    throw IllegalArgumentException("Invalid registry host:port '$rawHost'")
                }
                val effHost = if (h == "docker.io" || h == "index.docker.io") "registry-1.docker.io" else h
                "$effHost:$p"
            } else {
                "$normalizedHost:$defaultPort"
            }
        }
    }

    private val secretFile: File
        get() = File(vault.vaultRoot, FILE_NAME)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private fun loadRootLocked(): JSONObject {
        val f = secretFile
        if (!f.exists() || f.length() == 0L) {
            return JSONObject()
                .put("container_secrets", JSONObject())
                .put("registry_creds", JSONObject())
        }
        val bytes = f.readBytes()
        if (bytes.size < 20) {
            throw IOException("Corrupt oci_secrets.enc (${bytes.size} bytes) — refusing plaintext fallback")
        }
        val ivLen = bytes[0].toInt() and 0xFF
        if (ivLen < 8 || 1 + ivLen >= bytes.size) {
            throw IOException("Invalid IV length $ivLen in oci_secrets.enc")
        }
        val iv = bytes.copyOfRange(1, 1 + ivLen)
        val ct = bytes.copyOfRange(1 + ivLen, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(ct).toString(Charsets.UTF_8)
        val root = JSONObject(plain)
        if (!root.has("container_secrets")) root.put("container_secrets", JSONObject())
        if (!root.has("registry_creds")) root.put("registry_creds", JSONObject())
        return root
    }

    private fun saveRootLocked(root: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(root.toString().toByteArray(Charsets.UTF_8))
        val blob = ByteArray(1 + iv.size + ct.size)
        blob[0] = iv.size.toByte()
        System.arraycopy(iv, 0, blob, 1, iv.size)
        System.arraycopy(ct, 0, blob, 1 + iv.size, ct.size)

        vault.vaultRoot.mkdirs()
        val tmp = File(vault.vaultRoot, "$FILE_NAME.tmp")
        if (tmp.exists()) tmp.delete()
        val rawFd = Os.open(
            tmp.absolutePath,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_TRUNC,
            0b110_000_000, // 0600 from creation (zero 0644 window!)
        )
        try {
            FileOutputStream(rawFd).use { fos ->
                fos.write(blob)
                fos.flush()
                runCatching { Os.fsync(rawFd) }
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        } finally {
            // Android libcore FileOutputStream(FileDescriptor) sets isFdOwner=false, so ALWAYS close rawFd here!
            runCatching { Os.close(rawFd) }
        }
        if (!tmp.renameTo(secretFile)) {
            tmp.delete()
            throw IOException("Failed to atomically install Keystore-encrypted oci_secrets.enc")
        }
    }

    /**
     * Single shared Fail-Closed OCI secret resolver used by BOTH `AegisViewModel` AND
     * `AegisForegroundService.runBootAutoStart()`:
     * - Propagates Hardware Keystore decryption errors when `oci_secrets.enc` exists.
     * - Rejects launch if ANY key listed in `cfg.secretEnvKeys` is missing from Keystore (prevents
     *   silently booting passwordless services!).
     * - Deduplicates plaintext `cfg.env` keys overridden by Keystore secrets.
     */
    @Synchronized
    override fun resolveContainerEnv(cfg: OciContainerConfig): List<String> =
        resolveEnvWithSecretsFailClosed(cfg, getContainerSecrets(cfg.id))

    /* ==================== Encrypted Container Secret `-e` Variables ==================== */

    @Synchronized
    override fun getContainerSecrets(containerId: Int): Map<String, String> {
        if (!secretFile.exists()) return emptyMap()
        val root = loadRootLocked()
        val ctObj = root.optJSONObject("container_secrets")?.optJSONObject(containerId.toString())
            ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = ctObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = ctObj.optString(k, "")
        }
        return out
    }

    @Synchronized
    override fun setContainerSecrets(containerId: Int, secrets: Map<String, String>) {
        val root = loadRootLocked()
        val all = root.getJSONObject("container_secrets")
        if (secrets.isEmpty()) {
            all.remove(containerId.toString())
        } else {
            val obj = JSONObject()
            for ((k, v) in secrets) {
                obj.put(k, v)
            }
            all.put(containerId.toString(), obj)
        }
        saveRootLocked(root)
    }

    @Synchronized
    override fun deleteContainerSecrets(containerId: Int) {
        if (!secretFile.exists()) return
        runCatching {
            val root = loadRootLocked()
            val all = root.optJSONObject("container_secrets") ?: return
            if (all.has(containerId.toString())) {
                all.remove(containerId.toString())
                saveRootLocked(root)
            }
        }
    }

    /* ==================== Encrypted Private OCI Registry Credentials ==================== */

    @Synchronized
    override fun listRegistryCredentials(): List<RegistryCredSummary> {
        val root = runCatching { loadRootLocked() }.getOrNull() ?: return emptyList()
        val creds = root.optJSONObject("registry_creds") ?: return emptyList()
        val out = mutableListOf<RegistryCredSummary>()
        val keys = creds.keys()
        while (keys.hasNext()) {
            val hp = keys.next()
            val o = creds.optJSONObject(hp) ?: continue
            out.add(RegistryCredSummary(hostPort = hp, username = o.optString("user", "")))
        }
        return out.sortedBy { it.hostPort }
    }

    @Synchronized
    override fun getRegistryCredential(host: String, effectivePort: Int): Pair<String, String>? {
        if (!secretFile.exists()) return null
        val key = runCatching { normalizeHostPort("$host:$effectivePort", effectivePort) }.getOrNull()
            ?: return null
        // Fail-Closed when oci_secrets.enc exists: NEVER swallow Keystore decrypt errors and fall back to public mirrors!
        val root = loadRootLocked()
        val o = root.optJSONObject("registry_creds")?.optJSONObject(key) ?: return null
        val user = o.optString("user", "")
        val pass = o.optString("pass", "")
        if (user.isEmpty() || pass.isEmpty()) return null
        return user to pass
    }

    @Synchronized
    override fun saveRegistryCredential(rawHost: String, username: String, password: String): String {
        val key = normalizeHostPort(rawHost, 443)
        val u = validateRegistryCredentialInputs(username, password)
        val root = loadRootLocked()
        val creds = root.getJSONObject("registry_creds")
        creds.put(key, JSONObject().put("user", u).put("pass", password))
        saveRootLocked(root)
        return key
    }

    @Synchronized
    override fun deleteRegistryCredential(hostPortKey: String) {
        if (!secretFile.exists()) return
        val root = loadRootLocked()
        val creds = root.optJSONObject("registry_creds") ?: return
        if (creds.has(hostPortKey)) {
            creds.remove(hostPortKey)
            saveRootLocked(root)
        }
    }

    @Synchronized
    override fun wipeKeystoreKey() {
        runCatching { secretFile.delete() }
        runCatching { File(vault.vaultRoot, "$FILE_NAME.tmp").delete() }
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        }
    }
}
