package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OciComposeParserTest {

    @Test
    fun parsesValidMultiServiceStackWithDependsOnHealthcheckAndKeystoreSecrets() {
        val yaml = """
            name: demo-web
            services:
              web:
                image: nginx:alpine
                ports:
                  - "18080:80"
                  - "0.0.0.0:15353:53/udp"
                environment:
                  APP_MODE: production
                  API_SECRET_TOKEN: super_secret_999
                volumes:
                  - web_data:/usr/share/nginx/html:ro
                restart: unless-stopped
                mem_limit: 256m
                depends_on:
                  cache:
                    condition: service_healthy
              cache:
                image: redis:7-alpine
                volumes:
                  - redis_data:/data
                healthcheck:
                  test: ["CMD", "redis-cli", "ping"]
                  interval: 10s
                  timeout: 3s
                  retries: 3
                  start_period: 5s
            volumes:
              web_data:
              redis_data:
        """.trimIndent()

        val stack = OciComposeParser.parse(yaml)
        assertEquals("demo-web", stack.stackName)
        assertEquals("pod_demo-web", stack.podId)
        assertEquals(listOf("redis_data", "web_data"), stack.declaredVolumes)
        // Topological sort puts `cache` BEFORE `web`!
        assertEquals(listOf("cache", "web"), stack.services.map { it.serviceName })

        val cache = stack.services[0]
        val hc = cache.healthcheck
        assertNotNull(hc)
        assertEquals(listOf("redis-cli", "ping"), hc!!.testCmd)
        assertEquals(10, hc.intervalSecs)
        assertEquals(3, hc.timeoutSecs)
        assertEquals(5, hc.startPeriodSecs)

        val web = stack.services[1]
        assertEquals(256, web.memoryLimitMb)
        assertEquals("unless_stopped", web.restartPolicy)
        assertEquals(listOf("APP_MODE=production"), web.plainEnv)
        assertEquals(mapOf("API_SECRET_TOKEN" to "super_secret_999"), web.secretEnv)
        assertEquals(2, web.ports.size)
        assertFalse(web.ports[0].bindLan)
        assertEquals("tcp", web.ports[0].protocol)
        assertTrue(web.ports[1].bindLan)
        assertEquals("udp", web.ports[1].protocol)
        assertTrue(web.volumes[0].readOnly)
        assertEquals(1, stack.warnings.size) // 0.0.0.0 LAN warning
    }

    @Test
    fun rejectsHostBindMountsAndDangerousDirectivesFailClosed() {
        val cases = listOf(
            "host bind /sdcard" to """
                services:
                  a:
                    image: alpine
                    volumes:
                      - /sdcard:/mnt
            """,
            "relative host bind" to """
                services:
                  a:
                    image: alpine
                    volumes:
                      - ./data:/data
            """,
            "network_mode host" to """
                services:
                  a:
                    image: alpine
                    network_mode: host
            """,
            "privileged true" to """
                services:
                  a:
                    image: alpine
                    privileged: true
            """,
            "cap_add" to """
                services:
                  a:
                    image: alpine
                    cap_add: [NET_ADMIN]
            """,
            "devices" to """
                services:
                  a:
                    image: alpine
                    devices: ["/dev/kvm:/dev/kvm"]
            """,
            "build directive" to """
                services:
                  a:
                    image: alpine
                    build: .
            """,
            "privileged host port < 1024" to """
                services:
                  a:
                    image: alpine
                    ports: ["80:80"]
            """,
            "circular depends_on" to """
                services:
                  a:
                    image: alpine
                    depends_on: [b]
                  b:
                    image: alpine
                    depends_on: [a]
            """,
            "shared named volume between two services" to """
                services:
                  a:
                    image: alpine
                    volumes: ["shared_vol:/a"]
                  b:
                    image: alpine
                    volumes: ["shared_vol:/b"]
            """,
            "env_file forbidden" to """
                services:
                  a:
                    image: alpine
                    env_file: .env
            """,
            "top-level secrets forbidden" to """
                services:
                  a:
                    image: alpine
                secrets:
                  my_sec:
                    file: /etc/passwd
            """,
            "service configs forbidden" to """
                services:
                  a:
                    image: alpine
                    configs: [app_cfg]
            """,
            "protected volume target /etc" to """
                services:
                  a:
                    image: alpine
                    volumes: ["v1:/etc/"]
            """,
            "duplicate normalized volume target" to """
                services:
                  a:
                    image: alpine
                    volumes: ["v1:/data", "v2:/data/"]
            """,
            "shared pod duplicate container port" to """
                services:
                  a:
                    image: nginx:alpine
                    ports: ["18080:80"]
                  b:
                    image: nginx:alpine
                    ports: ["18081:80"]
            """,
            "reserved env key AEGIS_OCI" to """
                services:
                  a:
                    image: alpine
                    environment:
                      AEGIS_OCI: "0"
            """,
            "empty CMD-SHELL healthcheck" to """
                services:
                  a:
                    image: alpine
                    healthcheck:
                      test: ["CMD-SHELL", "   "]
            """,
        )

        for ((label, yaml) in cases) {
            try {
                OciComposeParser.parse(yaml.trimIndent())
                fail("Expected Compose parser to reject: $label")
            } catch (_: Exception) {
                // Expected Fail-Closed rejection!
            }
        }
    }

    @Test
    fun rejectsDeepNestingBombAndAliasBombWithoutStackOverflow() {
        val deepBomb = "a: " + "[".repeat(10_000) + "]".repeat(10_000)
        try {
            OciComposeParser.parse(deepBomb)
            fail("Expected nesting bomb to be rejected safely")
        } catch (_: SecurityException) {
            // Expected iterative Parse() depth rejection (zero StackOverflowError!)
        }

        val aliasBomb = """
            a: &a ["x", "x", "x", "x", "x"]
            b: &b [*a, *a, *a, *a, *a]
            c: &c [*b, *b, *b, *b, *b]
            d: &d [*c, *c, *c, *c, *c]
            services:
              s:
                image: alpine
        """.trimIndent()
        try {
            OciComposeParser.parse(aliasBomb)
            fail("Expected alias bomb to be rejected safely")
        } catch (_: Exception) {
            // Expected alias limit rejection
        }
    }

    @Test
    fun handlesHugeNumbersAndNoneHealthcheckSafelyWithoutOverflow() {
        val yaml = """
            services:
              app:
                image: alpine
                mem_limit: 999999999999999999999999g
                healthcheck:
                  test: "NONE"
                  interval: 999999999999999999999h
        """.trimIndent()
        val stack = OciComposeParser.parse(yaml)
        assertEquals(16384, stack.services[0].memoryLimitMb)
        assertEquals(null, stack.services[0].healthcheck)
        assertEquals(86400, OciComposeParser.parseDurationSecs("999999999999999999999h", 30))
    }

    @Test
    fun ociUidBlocksAreNetdExemptAndStayBelowIntMax() {
        assertEquals(200_008_000, VaultManager.computeOciUidBase(100))
        assertEquals(200_108_000, VaultManager.computeOciUidBase(101))
        assertEquals(1_999_908_000, VaultManager.computeOciUidBase(100 + 17_999))
        assertEquals(200_008_000, VaultManager.computeOciUidBase(100 + 18_000))
        for (instId in 100..600) {
            val base = VaultManager.computeOciUidBase(instId)
            val max = base + 99
            assertTrue("base out of range: $base", base in 200_008_000..1_999_908_000)
            assertTrue("max must stay below Int.MAX_VALUE: $max", max < Int.MAX_VALUE)
            assertEquals("appId must be unassigned 8000 (< 10000)", 8_000, base % 100_000)
            assertEquals("block must stay inside one synthetic user", base / 100_000, max / 100_000)
        }
    }

    @Test
    fun parsesPosixArgvQuotingAndRejectsUnclosedQuotes() {
        assertEquals(
            listOf("/bin/sh", "-c", "echo 'hello world'"),
            OciComposeParser.parsePosixArgv("""/bin/sh -c "echo 'hello world'""""),
        )
        assertEquals(
            listOf("redis-server", "--save", "60 1"),
            OciComposeParser.parsePosixArgv("redis-server --save '60 1'"),
        )
        try {
            OciComposeParser.parsePosixArgv("sh -c 'unclosed")
            fail("Expected unclosed quote rejection")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun parsesLongFormPortsVolumesAndTcpPortHealthcheck() {
        val yaml = """
            name: longform
            services:
              api:
                image: ghcr.io/demo/api:1.0
                ports:
                  - target: 8080
                    published: 18080
                    protocol: tcp
                    host_ip: 127.0.0.1
                volumes:
                  - type: volume
                    source: api_data
                    target: /var/lib/api
                    read_only: false
                healthcheck:
                  tcp_port: 8080
                  interval: 15s
                  timeout: 4s
        """.trimIndent()
        val stack = OciComposeParser.parse(yaml)
        val api = stack.services.single()
        assertEquals(18080, api.ports.single().hostPort)
        assertEquals(8080, api.ports.single().containerPort)
        assertFalse(api.ports.single().bindLan)
        assertEquals("api_data", api.volumes.single().volumeName)
        assertEquals("/var/lib/api", api.volumes.single().targetPath)
        val hc = api.healthcheck!!
        assertEquals(8080, hc.tcpPort)
        assertEquals(15, hc.intervalSecs)
    }

    @Test
    fun rejectsDuplicateKeysAndBindVolumeTypeInLongForm() {
        val dupKeys = """
            services:
              a:
                image: alpine
                image: busybox
        """.trimIndent()
        try {
            OciComposeParser.parse(dupKeys)
            fail("Expected duplicate YAML key rejection")
        } catch (_: Exception) {
            // Expected
        }

        val bindVol = """
            services:
              a:
                image: alpine
                volumes:
                  - type: bind
                    source: /tmp
                    target: /mnt
        """.trimIndent()
        try {
            OciComposeParser.parse(bindVol)
            fail("Expected type: bind rejection")
        } catch (_: SecurityException) {
            // Expected
        }
    }
}
