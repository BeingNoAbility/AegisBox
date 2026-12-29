package io.github.beingnoability.aegisbox.core

import java.security.MessageDigest

/**
 * Single source of truth for deterministic Keystore-backed domain-separated SHA-256 token
 * derivation and constant-time comparison across `DaemonTransport`, `AegisVpnProxy`,
 * `AegisNetRelay`, `AegisForegroundService`, and UI controllers.
 */
object TokenDeriver {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256Hex(text: String): String =
        sha256Hex(text.toByteArray(Charsets.UTF_8))

    /**
     * Derive a domain-separated lowercase hex token (`1..64` hex chars) from a Keystore master token.
     */
    fun derive(masterToken: String, domain: String, hexLength: Int = 64): String {
        require(masterToken.isNotBlank()) { "Master token must not be blank" }
        require(domain.isNotBlank()) { "Token domain must not be blank" }
        require(hexLength in 1..64) { "Token hexLength must be 1..64 (got $hexLength)" }
        val full = sha256Hex("$masterToken:$domain")
        return if (hexLength < full.length) full.take(hexLength) else full
    }

    fun deriveControlScopeToken(masterToken: String): String =
        derive(masterToken, "ctrl", 64)

    fun deriveVpnProxyPassword(masterToken: String): String =
        derive(masterToken, "vpn_proxy", 32)

    fun deriveVpnProxyUnixToken(masterToken: String): String =
        derive(masterToken, "vpn_proxy_unix_v1", 64)

    fun deriveNetRelayToken(masterToken: String): String =
        derive(masterToken, "net_relay_v1", 64)

    fun deriveAudioToken(masterToken: String, instId: Int): String =
        derive(masterToken, "audio:$instId", 64)

    fun deriveSudoToken(masterToken: String, instId: Int): String =
        derive(masterToken, "sudo:$instId", 32)

    fun deriveOciCtlToken(masterToken: String, instId: Int): String =
        derive(masterToken, "ocictl:$instId", 64)

    fun derivePresenterToken(masterToken: String, instId: Int): String =
        derive(masterToken, "presenter:$instId", 64)

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)
}
