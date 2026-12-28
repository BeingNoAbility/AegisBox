package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OciSecretPolicyTest {

    @Test
    fun detectsSecretLookingEnvironmentKeys() {
        val secretKeys = listOf(
            "POSTGRES_PASSWORD",
            "MYSQL_ROOT_PWD",
            "API_SECRET",
            "GITHUB_TOKEN",
            "JWT_PRIVATE_KEY",
            "AWS_ACCESS_KEY_ID",
            "DOCKER_AUTH_CONFIG",
            "DB_CREDENTIAL",
        )
        for (k in secretKeys) {
            assertTrue("Expected '$k' to be classified as secret", OciSecretStore.isLikelySecretEnvKey(k))
        }
        for (plain in listOf("NODE_ENV", "TZ", "PORT", "LOG_LEVEL", "NGINX_HOST", "REDIS_PORT")) {
            assertFalse("Expected '$plain' NOT to be classified as secret", OciSecretStore.isLikelySecretEnvKey(plain))
        }
    }

    @Test
    fun validatesSecretEnvKeySyntax() {
        assertTrue(OciSecretStore.isValidSecretEnvKey("API_TOKEN"))
        assertTrue(OciSecretStore.isValidSecretEnvKey("_PRIVATE_1"))
        assertFalse(OciSecretStore.isValidSecretEnvKey(""))
        assertFalse(OciSecretStore.isValidSecretEnvKey("1BAD_START"))
        assertFalse(OciSecretStore.isValidSecretEnvKey("BAD-DASH"))
        assertFalse(OciSecretStore.isValidSecretEnvKey("BAD=EQ"))
        assertFalse(OciSecretStore.isValidSecretEnvKey("A".repeat(129)))
    }

    @Test
    fun redactsSecretValuesNeverExposingPlaintext() {
        val secret = "super-sensitive-db-pass-2026"
        val redacted = OciSecretStore.redactSecretForLog(secret)
        assertFalse(redacted.contains(secret))
        assertFalse(redacted.contains("sensitive"))
        assertTrue(redacted.contains("REDACTED"))
        assertEquals("<empty>", OciSecretStore.redactSecretForLog(""))
    }

    @Test
    fun normalizesRegistryHostPortAndDockerHubAliases() {
        assertEquals("registry-1.docker.io:443", OciSecretStore.normalizeHostPort("docker.io"))
        assertEquals("registry-1.docker.io:443", OciSecretStore.normalizeHostPort("https://index.docker.io/v2/"))
        assertEquals("ghcr.io:443", OciSecretStore.normalizeHostPort("HTTPS://GHCR.IO"))
        assertEquals("reg.internal.corp:5000", OciSecretStore.normalizeHostPort("https://reg.internal.corp:5000/v2"))
    }

    @Test
    fun rejectsMalformedRegistryHostsAndPorts() {
        val invalid = listOf(
            "",
            "   ",
            "evil.com?x=1",
            "evil.com#frag",
            "user@evil.com",
            "evil.com:0",
            "evil.com:70000",
            "evil.com:abc",
            ":443",
            "bad\r\nhost",
        )
        for (raw in invalid) {
            try {
                OciSecretStore.normalizeHostPort(raw)
                fail("Expected normalizeHostPort to reject '$raw'")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }
    }

    @Test
    fun validatesRegistryCredentialInputsStrictly() {
        assertEquals("alice", OciSecretStore.validateRegistryCredentialInputs("  alice  ", "ghp_valid123"))
        for ((u, p) in listOf(
            "" to "pass",
            "   " to "pass",
            "alice" to "",
            "bad:user" to "pass",
            "bad\nuser" to "pass",
            "alice" to "bad\u0000pass",
        )) {
            try {
                OciSecretStore.validateRegistryCredentialInputs(u, p)
                fail("Expected credential validation to reject ($u, $p)")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }
    }

    @Test
    fun resolvesContainerEnvFailClosedAndDeduplicatesOverrides() {
        val cfg = OciContainerConfig(
            id = 100,
            name = "db",
            imageRef = "postgres:16-alpine",
            sizeGb = 2,
            ociUidBase = 200_008_000,
            env = listOf("POSTGRES_DB=app", "POSTGRES_PASSWORD=stale_plain"),
            secretEnvKeys = listOf("POSTGRES_PASSWORD"),
        )
        val merged = OciSecretStore.resolveEnvWithSecretsFailClosed(cfg, mapOf("POSTGRES_PASSWORD" to "keystore_val"))
        assertTrue("POSTGRES_DB=app" in merged)
        assertTrue("POSTGRES_PASSWORD=keystore_val" in merged)
        assertFalse("POSTGRES_PASSWORD=stale_plain" in merged)
    }

    @Test
    fun rejectsLaunchWhenDeclaredKeystoreSecretIsMissing() {
        val cfg = OciContainerConfig(
            id = 101,
            name = "db",
            imageRef = "postgres:16-alpine",
            sizeGb = 2,
            ociUidBase = 200_108_000,
            secretEnvKeys = listOf("POSTGRES_PASSWORD", "REPL_TOKEN"),
        )
        try {
            OciSecretStore.resolveEnvWithSecretsFailClosed(cfg, mapOf("POSTGRES_PASSWORD" to "ok"))
            fail("Expected fail-closed IllegalStateException for missing REPL_TOKEN")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("REPL_TOKEN"))
        }
    }
}
