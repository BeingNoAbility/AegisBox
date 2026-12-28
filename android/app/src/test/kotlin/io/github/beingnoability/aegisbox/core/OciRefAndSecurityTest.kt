package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL

class OciRefAndSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val validDigestHex = "a".repeat(64)

    @Test
    fun parsesDockerHubShortAndLibraryRefs() {
        val alpine = OciRefAndSecurity.parseImageRef("alpine")
        assertEquals("registry-1.docker.io", alpine.registry)
        assertEquals("library/alpine", alpine.repository)
        assertEquals("latest", alpine.reference)
        assertEquals("alpine:latest", alpine.canonicalName)

        val nginx = OciRefAndSecurity.parseImageRef("nginx:1.27-alpine")
        assertEquals("registry-1.docker.io", nginx.registry)
        assertEquals("library/nginx", nginx.repository)
        assertEquals("1.27-alpine", nginx.reference)
        assertEquals("nginx:1.27-alpine", nginx.canonicalName)

        val userRepo = OciRefAndSecurity.parseImageRef("bitnami/redis:7.2")
        assertEquals("registry-1.docker.io", userRepo.registry)
        assertEquals("bitnami/redis", userRepo.repository)
        assertEquals("7.2", userRepo.reference)
        assertEquals("bitnami/redis:7.2", userRepo.canonicalName)
    }

    @Test
    fun normalizesDockerIoAndIndexDockerIoRegistries() {
        val d1 = OciRefAndSecurity.parseImageRef("docker.io/redis:7-alpine")
        assertEquals("registry-1.docker.io", d1.registry)
        assertEquals("library/redis", d1.repository)
        assertEquals("redis:7-alpine", d1.canonicalName)

        val d2 = OciRefAndSecurity.parseImageRef("index.docker.io/library/postgres:16")
        assertEquals("registry-1.docker.io", d2.registry)
        assertEquals("library/postgres", d2.repository)
        assertEquals("postgres:16", d2.canonicalName)
    }

    @Test
    fun parsesCustomRegistryWithPortAndNestedPath() {
        val ghcr = OciRefAndSecurity.parseImageRef("ghcr.io/org/sub/service:v2.1.0")
        assertEquals("ghcr.io", ghcr.registry)
        assertEquals("org/sub/service", ghcr.repository)
        assertEquals("v2.1.0", ghcr.reference)
        assertEquals("ghcr.io/org/sub/service:v2.1.0", ghcr.canonicalName)

        val customPort = OciRefAndSecurity.parseImageRef("registry.example.com:5000/team/app:release-1")
        assertEquals("registry.example.com:5000", customPort.registry)
        assertEquals("team/app", customPort.repository)
        assertEquals("release-1", customPort.reference)
        assertEquals("registry.example.com:5000/team/app:release-1", customPort.canonicalName)
    }

    @Test
    fun parsesPinnedSha256DigestAndTagPlusDigestRefs() {
        val pinned = OciRefAndSecurity.parseImageRef("alpine@sha256:$validDigestHex")
        assertEquals("registry-1.docker.io", pinned.registry)
        assertEquals("library/alpine", pinned.repository)
        assertEquals("sha256:$validDigestHex", pinned.reference)
        assertEquals("alpine@sha256:$validDigestHex", pinned.canonicalName)

        val tagAndDigest = OciRefAndSecurity.parseImageRef("ghcr.io/foo/bar:1.0@sha256:${validDigestHex.uppercase()}")
        assertEquals("ghcr.io", tagAndDigest.registry)
        assertEquals("foo/bar", tagAndDigest.repository)
        assertEquals("sha256:$validDigestHex", tagAndDigest.reference)
        assertEquals("ghcr.io/foo/bar@sha256:$validDigestHex", tagAndDigest.canonicalName)
    }

    @Test
    fun rejectsMalformedTraversalCrlfAndQueryInjectionRefs() {
        val badRefs = listOf(
            "",
            "   ",
            "alpine:latest\r\nX-Injected: 1",
            "alpine?foo=bar",
            "alpine#frag",
            "alpine\\evil",
            "../etc/passwd:latest",
            "ghcr.io/org/../secret:latest",
            "alpine:-badtag",
            "alpine@sha256:nothex",
            "alpine@sha256:1234",
            "user@evil.com/alpine:latest",
            "ghcr.io//empty:latest",
        )
        for (raw in badRefs) {
            try {
                OciRefAndSecurity.parseImageRef(raw)
                fail("Expected parseImageRef to reject '$raw'")
            } catch (_: Exception) {
                // Expected rejection
            }
        }
    }

    @Test
    fun stripsBasicAndBearerAuthorizationCrossOriginPerCve202015157() {
        // Hop 0 same-origin sends Basic auth
        val h0Basic = OciRefAndSecurity.computeAuthorizationHeader(
            hop = 0,
            sameOrigin = true,
            basicAuth = "alice" to "s3cr3t",
            bearerToken = null,
        )
        assertNotNull(h0Basic)
        assertTrue(h0Basic!!.startsWith("Basic "))

        // Hop 1 even same-origin NEVER re-sends Basic auth
        val h1Basic = OciRefAndSecurity.computeAuthorizationHeader(
            hop = 1,
            sameOrigin = true,
            basicAuth = "alice" to "s3cr3t",
            bearerToken = null,
        )
        assertNull(h1Basic)

        // Same-origin sends Bearer token
        val h1Bearer = OciRefAndSecurity.computeAuthorizationHeader(
            hop = 1,
            sameOrigin = true,
            basicAuth = null,
            bearerToken = "jwt_tok_123",
        )
        assertEquals("Bearer jwt_tok_123", h1Bearer)

        // Cross-origin redirect (e.g. Docker Hub -> R2/S3) MUST strip BOTH Basic and Bearer!
        assertNull(
            OciRefAndSecurity.computeAuthorizationHeader(
                hop = 0,
                sameOrigin = false,
                basicAuth = "alice" to "s3cr3t",
                bearerToken = "jwt_tok_123",
            )
        )
        assertNull(
            OciRefAndSecurity.computeAuthorizationHeader(
                hop = 1,
                sameOrigin = false,
                basicAuth = null,
                bearerToken = "jwt_tok_123",
            )
        )
    }

    @Test
    fun sameOriginChecksBothHostAndEffectivePort() {
        assertTrue(OciRefAndSecurity.isSameOrigin("registry-1.docker.io", 443, URL("https://registry-1.docker.io/v2/")))
        assertTrue(OciRefAndSecurity.isSameOrigin("registry-1.docker.io", 443, URL("https://REGISTRY-1.DOCKER.IO:443/v2/")))
        assertFalse(OciRefAndSecurity.isSameOrigin("registry-1.docker.io", 443, URL("https://registry-1.docker.io:8443/v2/")))
        assertFalse(OciRefAndSecurity.isSameOrigin("registry-1.docker.io", 443, URL("https://production.cloudflare.docker.com/blob")))
    }

    @Test
    fun safeResolveChildBlocksTraversalAndConfinesPaths() {
        val root = tempFolder.newFolder("stage")
        val ok = OciRefAndSecurity.safeResolveChild(root, "blobs/sha256/abcdef")
        assertTrue(ok.path.startsWith(root.canonicalPath + File.separator))

        for (bad in listOf("../escape", "blobs/../../escape", "..\\escape", "", "/")) {
            try {
                OciRefAndSecurity.safeResolveChild(root, bad)
                fail("Expected safeResolveChild to reject '$bad'")
            } catch (_: SecurityException) {
                // Expected
            }
        }
    }

    @Test
    fun validateConfigOsArchAcceptsMatchingAndRejectsMismatches() {
        val okJson = Json.parseToJsonElement("""{"os":"linux","architecture":"arm64"}""").jsonObject
        assertEquals("arm64", OciRefAndSecurity.validateConfigOsArch(okJson, "arm64", "alpine"))

        val wrongArch = Json.parseToJsonElement("""{"os":"linux","architecture":"amd64"}""").jsonObject
        try {
            OciRefAndSecurity.validateConfigOsArch(wrongArch, "arm64", "alpine")
            fail("Expected arch mismatch rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Architecture mismatch"))
        }

        val wrongOs = Json.parseToJsonElement("""{"os":"windows","architecture":"arm64"}""").jsonObject
        try {
            OciRefAndSecurity.validateConfigOsArch(wrongOs, "arm64", "alpine")
            fail("Expected OS mismatch rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Unsupported OCI OS"))
        }
    }

    @Test
    fun parsesExposedPortsDeduplicatedSortedAndBounded() {
        val cfg = Json.parseToJsonElement(
            """{"ExposedPorts":{"443/tcp":{},"80/tcp":{},"80/udp":{},"99999/tcp":{},"bad/tcp":{},"53/udp":{}}}"""
        ).jsonObject
        assertEquals(listOf(53, 80, 443), OciRefAndSecurity.parseExposedPorts(cfg))
    }

    @Test
    fun parsesOciConfigHealthcheckCmdAndCmdShellWithNanoClamping() {
        val cfgCmd = Json.parseToJsonElement(
            """
            {
              "Healthcheck": {
                "Test": ["CMD", "redis-cli", "ping"],
                "Interval": 15000000000,
                "Timeout": 2500000000,
                "StartPeriod": 5000000000,
                "Retries": 4
              }
            }
            """.trimIndent()
        ).jsonObject
        val hc = OciRefAndSecurity.parseOciConfigHealthcheck(cfgCmd)
        assertNotNull(hc)
        assertEquals(listOf("redis-cli", "ping"), hc!!.testCmd)
        assertEquals(15, hc.intervalSecs)
        assertEquals(3, hc.timeoutSecs) // ceiling(2.5s) = 3s
        assertEquals(5, hc.startPeriodSecs)
        assertEquals(4, hc.retries)

        val cfgShell = Json.parseToJsonElement(
            """
            {
              "Healthcheck": {
                "Test": ["CMD-SHELL", "curl -f http://127.0.0.1/ || exit 1"],
                "Interval": 9223372036854775807
              }
            }
            """.trimIndent()
        ).jsonObject
        val hcShell = OciRefAndSecurity.parseOciConfigHealthcheck(cfgShell)
        assertNotNull(hcShell)
        assertEquals(listOf("/bin/sh", "-c", "curl -f http://127.0.0.1/ || exit 1"), hcShell!!.testCmd)
        assertEquals(300, hcShell.intervalSecs) // Long.MAX_VALUE clamped without overflow!
    }

    @Test
    fun returnsNullForNoneOrBlankOciConfigHealthcheck() {
        val noneCfg = Json.parseToJsonElement("""{"Healthcheck":{"Test":["NONE"]}}""").jsonObject
        assertNull(OciRefAndSecurity.parseOciConfigHealthcheck(noneCfg))

        val blankShell = Json.parseToJsonElement("""{"Healthcheck":{"Test":["CMD-SHELL","   "]}}""").jsonObject
        assertNull(OciRefAndSecurity.parseOciConfigHealthcheck(blankShell))
    }

    @Test
    fun readBoundedUtf8EnforcesMaxByteCap() {
        val ok = OciRefAndSecurity.readBoundedUtf8(ByteArrayInputStream("hello".toByteArray()), maxBytes = 10)
        assertEquals("hello", ok)
        try {
            OciRefAndSecurity.readBoundedUtf8(ByteArrayInputStream("0123456789ABCDEF".toByteArray()), maxBytes = 10)
            fail("Expected oversized stream rejection")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun registryHostAndPortParsesDefaultAndExplicitPorts() {
        assertEquals("registry-1.docker.io" to 443, OciRefAndSecurity.registryHostAndPort("registry-1.docker.io"))
        assertEquals("myreg.example.com" to 5000, OciRefAndSecurity.registryHostAndPort("MYREG.EXAMPLE.COM:5000"))
    }
}
