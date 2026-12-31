package io.github.beingnoability.aegisbox.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

data class GeneratedSshKeyPair(
    val publicKeyLine: String,
    val privateKeyPem: String,
    val fingerprintSha256: String,
)

sealed class SshKeyValidationResult {
    data class Valid(
        val normalized: String,
        val keyType: String,
        val comment: String,
        val fingerprintSha256: String,
    ) : SshKeyValidationResult()

    data object Invalid : SshKeyValidationResult()
}

/**
 * Pure JDK/Conscrypt OpenSSH ECDSA P-256 (`ecdsa-sha2-nistp256`) key generator and strict
 * anti-injection `authorized_keys` validator. Zero third-party cryptographic dependencies;
 * identical behavior on Android API 33–37 (Conscrypt/BoringSSL) and JVM JDK 21.
 */
object SshKeyTools {
    const val MAX_AUTHORIZED_KEYS = 8
    const val MAX_PUBLIC_KEY_LEN = 4096
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535
    const val DEFAULT_PORT_BASE = 2200

    private const val KEY_TYPE_ECDSA_P256 = "ecdsa-sha2-nistp256"
    private const val CURVE_NAME_P256 = "nistp256"
    private const val OPENSSH_KEY_V1_MAGIC = "openssh-key-v1\u0000"
    private const val PEM_LINE_WIDTH = 70

    val ALLOWED_KEY_TYPES: Set<String> = setOf(
        "ssh-ed25519",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "ssh-rsa",
    )

    private val COMMENT_RE = Regex("^[A-Za-z0-9._@+:-]{1,64}$")
    private val BASE64_TOKEN_RE = Regex("^[A-Za-z0-9+/]+=*$")

    fun resolveEffectivePort(instanceId: Int, configuredPort: Int): Int =
        if (configuredPort in MIN_PORT..MAX_PORT) {
            configuredPort
        } else {
            (DEFAULT_PORT_BASE + instanceId).coerceIn(MIN_PORT, MAX_PORT)
        }

    fun collectUsedTcpPortsExcluding(
        instanceId: Int,
        linuxInstances: List<InstanceConfig>,
        ociContainers: List<OciContainerConfig>,
    ): Set<Int> {
        val used = HashSet<Int>()
        for (inst in linuxInstances) {
            if (inst.id == instanceId) continue
            if (inst.ssh.enabled || inst.ssh.port in MIN_PORT..MAX_PORT) {
                used.add(resolveEffectivePort(inst.id, inst.ssh.port))
            }
        }
        for (ct in ociContainers) {
            for (p in ct.ports) {
                if (p.hostPort in MIN_PORT..MAX_PORT && !p.protocol.equals("udp", ignoreCase = true)) {
                    used.add(p.hostPort)
                }
            }
        }
        return used
    }

    fun generateEcdsaP256KeyPair(comment: String = "aegisbox"): GeneratedSshKeyPair {
        val safeComment = comment.trim().takeIf { COMMENT_RE.matches(it) } ?: "aegisbox"
        val rng = SecureRandom()
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val priv = kp.private as ECPrivateKey
        require(priv.s.signum() > 0) { "ECDSA private scalar must be positive" }

        val qBytes = ByteArray(65)
        qBytes[0] = 0x04
        val xBytes = fixedUnsigned32(pub.w.affineX)
        val yBytes = fixedUnsigned32(pub.w.affineY)
        System.arraycopy(xBytes, 0, qBytes, 1, 32)
        System.arraycopy(yBytes, 0, qBytes, 33, 32)

        val pubBlob = ByteArrayOutputStream(128).apply {
            writeSshString(this, KEY_TYPE_ECDSA_P256)
            writeSshString(this, CURVE_NAME_P256)
            writeSshBytes(this, qBytes)
        }.toByteArray()

        val checkInt = rng.nextInt()
        val privSection = ByteArrayOutputStream(256).apply {
            writeUint32(this, checkInt)
            writeUint32(this, checkInt)
            writeSshString(this, KEY_TYPE_ECDSA_P256)
            writeSshString(this, CURVE_NAME_P256)
            writeSshBytes(this, qBytes)
            writeSshMpint(this, priv.s)
            writeSshString(this, safeComment)
            var pad = 1
            while (size() % 8 != 0) {
                write(pad++)
            }
        }.toByteArray()

        val outerBlob = ByteArrayOutputStream(512).apply {
            write(OPENSSH_KEY_V1_MAGIC.toByteArray(Charsets.US_ASCII))
            writeSshString(this, "none")
            writeSshString(this, "none")
            writeSshBytes(this, ByteArray(0))
            writeUint32(this, 1)
            writeSshBytes(this, pubBlob)
            writeSshBytes(this, privSection)
        }.toByteArray()

        val encoder = Base64.getEncoder()
        val pubB64 = encoder.encodeToString(pubBlob)
        val wrappedPriv = encoder.encodeToString(outerBlob)
            .chunked(PEM_LINE_WIDTH)
            .joinToString("\n")
        val privateKeyPem = buildString {
            append("-----BEGIN OPENSSH PRIVATE KEY-----\n")
            append(wrappedPriv)
            append("\n-----END OPENSSH PRIVATE KEY-----\n")
        }

        return GeneratedSshKeyPair(
            publicKeyLine = "$KEY_TYPE_ECDSA_P256 $pubB64 $safeComment",
            privateKeyPem = privateKeyPem,
            fingerprintSha256 = sha256Fingerprint(pubBlob),
        )
    }

    /**
     * Strict OpenSSH `authorized_keys` single-line validator & normalizer.
     * Blocks control chars / newlines, prefix options (`command="..."`, `permitopen=...`),
     * unsupported key types, forged Base64 headers, and shell metacharacters in comments.
     */
    fun validateAndNormalizePublicKey(raw: String): SshKeyValidationResult {
        if (raw.length > MAX_PUBLIC_KEY_LEN) return SshKeyValidationResult.Invalid
        val trimmed = raw.trim { it == ' ' || it == '\t' }
        if (trimmed.isEmpty() || trimmed.length > MAX_PUBLIC_KEY_LEN) {
            return SshKeyValidationResult.Invalid
        }
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
            return SshKeyValidationResult.Invalid
        }

        val tokens = trimmed.split(' ').filter { it.isNotEmpty() }
        if (tokens.size !in 2..3) return SshKeyValidationResult.Invalid

        val keyType = tokens[0]
        if (keyType !in ALLOWED_KEY_TYPES) return SshKeyValidationResult.Invalid

        val base64Blob = tokens[1]
        if (base64Blob.isEmpty() || base64Blob.length % 4 != 0 || !BASE64_TOKEN_RE.matches(base64Blob)) {
            return SshKeyValidationResult.Invalid
        }
        val decoded = runCatching { Base64.getDecoder().decode(base64Blob) }.getOrNull()
            ?: return SshKeyValidationResult.Invalid
        if (decoded.size < 16) return SshKeyValidationResult.Invalid
        if (Base64.getEncoder().encodeToString(decoded) != base64Blob) {
            return SshKeyValidationResult.Invalid
        }

        val embeddedLen = ((decoded[0].toInt() and 0xFF) shl 24) or
            ((decoded[1].toInt() and 0xFF) shl 16) or
            ((decoded[2].toInt() and 0xFF) shl 8) or
            (decoded[3].toInt() and 0xFF)
        if (embeddedLen <= 0 || embeddedLen > decoded.size - 4 || 4 + embeddedLen >= decoded.size) {
            return SshKeyValidationResult.Invalid
        }
        val embeddedType = String(decoded, 4, embeddedLen, Charsets.US_ASCII)
        if (embeddedType != keyType) return SshKeyValidationResult.Invalid

        val comment = if (tokens.size == 3) {
            val c = tokens[2]
            if (!COMMENT_RE.matches(c)) return SshKeyValidationResult.Invalid
            c
        } else {
            ""
        }

        val normalized = if (comment.isEmpty()) "$keyType $base64Blob" else "$keyType $base64Blob $comment"
        return SshKeyValidationResult.Valid(
            normalized = normalized,
            keyType = keyType,
            comment = comment,
            fingerprintSha256 = sha256Fingerprint(decoded),
        )
    }

    /** Validate, deduplicate by SHA-256 key fingerprint, and cap at [MAX_AUTHORIZED_KEYS]. */
    fun sanitizeAuthorizedKeys(keys: List<String>): List<String> {
        val seenFingerprints = LinkedHashSet<String>()
        val result = ArrayList<String>(minOf(keys.size, MAX_AUTHORIZED_KEYS))
        for (raw in keys) {
            val parsed = validateAndNormalizePublicKey(raw) as? SshKeyValidationResult.Valid ?: continue
            if (seenFingerprints.add(parsed.fingerprintSha256)) {
                result.add(parsed.normalized)
                if (result.size >= MAX_AUTHORIZED_KEYS) break
            }
        }
        return result
    }

    internal fun fixedUnsigned32(v: BigInteger): ByteArray {
        require(v.signum() >= 0) { "EC coordinate must be non-negative" }
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size == 33 && raw[0] == 0.toByte() -> raw.copyOfRange(1, 33)
            raw.size < 32 -> ByteArray(32).also { out ->
                System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
            }
            else -> throw IllegalStateException("EC P-256 coordinate exceeds 32 bytes: ${raw.size}")
        }
    }

    private fun sha256Fingerprint(pubBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(pubBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private fun writeUint32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeSshBytes(out: ByteArrayOutputStream, data: ByteArray) {
        writeUint32(out, data.size)
        out.write(data)
    }

    private fun writeSshString(out: ByteArrayOutputStream, value: String) {
        writeSshBytes(out, value.toByteArray(Charsets.UTF_8))
    }

    private fun writeSshMpint(out: ByteArrayOutputStream, value: BigInteger) {
        require(value.signum() > 0) { "SSH mpint scalar must be strictly positive" }
        // RFC 4251 §5: BigInteger.toByteArray() already emits minimal big-endian two's-complement
        // with a leading 0x00 byte whenever the MSB is set.
        writeSshBytes(out, value.toByteArray())
    }
}
