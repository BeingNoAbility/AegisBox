package com.aegisbox.app.core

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
}
