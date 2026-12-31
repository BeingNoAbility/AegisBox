package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AegisVpnProxyDialerTest {

    private fun ip(s: String): InetAddress = InetAddress.getByName(s)

    private class FakeDialNetwork(
        override val handle: Long,
        private val resolveFn: (String) -> Array<InetAddress>,
    ) : DialNetwork {
        val bindCalls = AtomicInteger(0)
        override fun getAllByName(host: String): Array<InetAddress> = resolveFn(host)
        override fun bindSocket(socket: Socket) {
            bindCalls.incrementAndGet()
        }
    }

    private class FakeSocket(
        private val onConnect: (FakeSocket, InetAddress, Int, Int) -> Unit,
    ) : Socket() {
        private val monitor = Object()
        private val closedFlag = AtomicBoolean(false)

        @Volatile
        var connectedTarget: InetAddress? = null

        @Volatile
        var lastTimeoutMs: Int = -1

        @Volatile
        var connectThread: Thread? = null

        override fun setTcpNoDelay(on: Boolean) {
            // No-op for pure-JVM fake socket
        }

        override fun isClosed(): Boolean = closedFlag.get()

        override fun close() {
            if (closedFlag.compareAndSet(false, true)) {
                synchronized(monitor) { monitor.notifyAll() }
            }
        }

        fun awaitUntilClosedOrTimeout(waitMs: Long): Boolean {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs.coerceAtLeast(1L))
            synchronized(monitor) {
                while (!closedFlag.get()) {
                    val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                    if (remMs <= 0L) return false
                    runCatching { monitor.wait(remMs) }
                }
                return true
            }
        }

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (closedFlag.get()) throw SocketException("Socket closed")
            val isa = endpoint as InetSocketAddress
            val addr = isa.address
            connectedTarget = addr
            lastTimeoutMs = timeout
            connectThread = Thread.currentThread()
            onConnect(this, addr, isa.port, timeout)
            if (closedFlag.get()) throw SocketException("Socket closed")
        }
    }

    private fun renderHttpFailure(err: ProxyDialException): String {
        val out = ByteArrayOutputStream()
        AegisVpnProxyDialer.writeHttpDialFailure(out, err)
        return out.toString(Charsets.ISO_8859_1.name())
    }

    @Test
    fun ordersCandidatesIpv4FirstDeduplicatesAndCapsAtEight() {
        val raw = arrayOf(
            ip("2001:db8::1"),
            ip("198.51.100.1"),
            ip("198.51.100.1"), // duplicate v4
            ip("2001:db8::2"),
            ip("2001:db8::1"), // duplicate v6
            ip("198.51.100.2"),
            ip("198.51.100.3"),
            ip("2001:db8::3"),
            ip("198.51.100.4"),
            ip("2001:db8::4"),
            ip("198.51.100.5"),
            ip("2001:db8::5"),
        )
        val ordered = AegisVpnProxyDialer.orderCandidates(raw)
        assertEquals(
            listOf(
                "198.51.100.1",
                "2001:db8:0:0:0:0:0:1",
                "198.51.100.2",
                "2001:db8:0:0:0:0:0:2",
                "198.51.100.3",
                "2001:db8:0:0:0:0:0:3",
                "198.51.100.4",
                "2001:db8:0:0:0:0:0:4",
            ),
            ordered.map { it.hostAddress },
        )

        // Unbalanced family mix still caps at 8 and preserves relative family order
        val unbalanced = arrayOf(
            ip("2001:db8::9"),
            ip("198.51.100.10"),
            ip("198.51.100.11"),
            ip("198.51.100.12"),
            ip("198.51.100.13"),
            ip("198.51.100.14"),
            ip("198.51.100.15"),
            ip("198.51.100.16"),
            ip("198.51.100.17"),
        )
        val orderedUnbalanced = AegisVpnProxyDialer.orderCandidates(unbalanced)
        assertEquals(AegisVpnProxyDialer.MAX_CANDIDATE_ADDRS, orderedUnbalanced.size)
        assertEquals("198.51.100.10", orderedUnbalanced[0].hostAddress)
        assertEquals("2001:db8:0:0:0:0:0:9", orderedUnbalanced[1].hostAddress)
        assertEquals("198.51.100.16", orderedUnbalanced[7].hostAddress)
    }

    @Test
    fun singleIpFastPathRunsOnCallingThreadWithZeroWorkerSpawn() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val targetIp = ip("198.18.0.42") // Fake-IP style single A record
        val net = FakeDialNetwork(101L) { arrayOf(targetIp) }
        val logs = CopyOnWriteArrayList<String>()

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { net },
            socketFactory = { FakeSocket { _, _, _, _ -> } },
            localIpsOverride = emptySet(),
            singleAttemptConnectTimeoutMs = 1_500L,
            totalDialDeadlineMs = 4_000L,
            failureLogger = { logs.add(it) },
        )
        dialer.use {
            val caller = Thread.currentThread()
            val sock = it.dial("fakeip.example.test", 443, "http_connect") as FakeSocket
            assertSame("Single-IP fast path must run directly on calling thread", caller, sock.connectThread)
            assertEquals(targetIp, sock.connectedTarget)
            assertTrue("Timeout must be capped by singleAttemptConnectTimeoutMs", sock.lastTimeoutMs in 1..1_500)
            assertEquals(1, net.bindCalls.get())
            assertTrue(activeSockets.contains(sock))
            assertTrue("Successful dial must not log failure", logs.isEmpty())
        }
    }

    @Test
    fun happyEyeballsFastIpWinsRaceAndClosesLosingSocketZeroFdLeak() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val slowIp = ip("198.51.100.1")
        val fastIp = ip("203.0.113.1")
        val created = CopyOnWriteArrayList<FakeSocket>()
        val slowStarted = CountDownLatch(1)

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { FakeDialNetwork(1L) { arrayOf(slowIp, fastIp) } },
            socketFactory = {
                FakeSocket { sock, addr, _, timeout ->
                    if (addr == slowIp) {
                        slowStarted.countDown()
                        val aborted = sock.awaitUntilClosedOrTimeout(timeout.toLong())
                        if (aborted) throw SocketException("Socket closed")
                        throw SocketTimeoutException("slow connect timed out")
                    }
                    // Ensure slowIp is in-flight before fastIp wins so loser cancellation is deterministically exercised
                    slowStarted.await(500, TimeUnit.MILLISECONDS)
                }.also { created.add(it) }
            },
            localIpsOverride = emptySet(),
            staggerDelayMs = 25L,
            perAttemptConnectTimeoutMs = 2_000L,
            totalDialDeadlineMs = 3_000L,
        )

        dialer.use {
            val startMs = System.currentTimeMillis()
            val winner = it.dial("dual.example.test", 443, "http_connect") as FakeSocket
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue(slowStarted.await(500, TimeUnit.MILLISECONDS))
            assertEquals(fastIp, winner.connectedTarget)
            assertFalse("Winning socket must stay open", winner.isClosed)
            assertTrue("Fast IP should win well before slow IP 2000ms timeout (took ${elapsedMs}ms)", elapsedMs < 400L)
            assertEquals("Only winning socket may remain in activeSockets", 1, activeSockets.size)
            assertTrue(activeSockets.contains(winner))

            val losers = created.filter { s -> s !== winner }
            assertEquals(1, losers.size)
            assertTrue("Losing slow socket must be closed immediately (0 FD leak)", losers[0].isClosed)
        }
    }

    @Test
    fun fastFailureImmediatelyWakesNextCandidateWithoutWaitingStaggerDelay() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val refusedIp = ip("198.51.100.10")
        val healthyIp = ip("203.0.113.10")

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { FakeDialNetwork(2L) { arrayOf(refusedIp, healthyIp) } },
            socketFactory = {
                FakeSocket { _, addr, _, _ ->
                    if (addr == refusedIp) throw ConnectException("Connection refused")
                }
            },
            localIpsOverride = emptySet(),
            staggerDelayMs = 1_000L, // deliberately long stagger to prove fast-fail bypasses it
            perAttemptConnectTimeoutMs = 2_000L,
            totalDialDeadlineMs = 3_000L,
        )

        dialer.use {
            val startMs = System.currentTimeMillis()
            val winner = it.dial("fastfail.example.test", 443, "socks5") as FakeSocket
            val elapsedMs = System.currentTimeMillis() - startMs
            assertEquals(healthyIp, winner.connectedTarget)
            assertTrue("Fast failure must wake next candidate immediately, not wait 1000ms (took ${elapsedMs}ms)", elapsedMs < 350L)
        }
    }

    @Test
    fun multipleBlackholeIpsRespectTotalDeadlineAndMapTo504AndSocks5TtlExpired() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val blackholes = (1..6).map { ip("198.51.100.$it") }.toTypedArray()
        val created = CopyOnWriteArrayList<FakeSocket>()

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { FakeDialNetwork(3L) { blackholes } },
            socketFactory = {
                FakeSocket { sock, _, _, timeout ->
                    val aborted = sock.awaitUntilClosedOrTimeout(timeout.toLong())
                    if (aborted) throw SocketException("Socket closed")
                    throw SocketTimeoutException("connect timed out")
                }.also { created.add(it) }
            },
            localIpsOverride = emptySet(),
            staggerDelayMs = 15L,
            perAttemptConnectTimeoutMs = 120L,
            totalDialDeadlineMs = 180L,
        )

        dialer.use {
            val startMs = System.currentTimeMillis()
            try {
                it.dial("blackhole.example.test", 443, "http_connect")
                fail("Expected ProxyDialException(CONNECT_TIMEOUT)")
            } catch (e: ProxyDialException) {
                val elapsedMs = System.currentTimeMillis() - startMs
                assertEquals(DialFailureKind.CONNECT_TIMEOUT, e.kind)
                assertEquals(0x06, e.kind.socks5Reply)
                assertTrue("Must respect total deadline ~180ms (took ${elapsedMs}ms)", elapsedMs < 600L)
                val httpResp = renderHttpFailure(e)
                assertTrue(httpResp.startsWith("HTTP/1.1 504 Gateway Timeout\r\n"))
                assertTrue(httpResp.contains("X-Aegis-Proxy-Error: connect_timeout\r\n"))
            }
            assertTrue("All blackhole sockets must be closed on timeout", created.all { s -> s.isClosed })
            assertTrue("activeSockets must be empty after failed dial", activeSockets.isEmpty())
        }
    }

    @Test
    fun transientDnsErrorAndNetworkSwitchRecoverWhileStableNxdomainFailsFastInOneLookup() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

        // 1) Transient EAI_AGAIN recovers on single retry
        val transientAttempts = AtomicInteger(0)
        val transientDialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = {
                FakeDialNetwork(10L) {
                    if (transientAttempts.incrementAndGet() == 1) {
                        throw UnknownHostException("android_getaddrinfo failed: EAI_AGAIN (Try again)")
                    }
                    arrayOf(ip("1.1.1.1"))
                }
            },
            socketFactory = { FakeSocket { _, _, _, _ -> } },
            localIpsOverride = emptySet(),
            dnsRetryBackoffMs = 10L,
            dnsRetryMinRemainingMs = 500L,
            totalDialDeadlineMs = 3_000L,
        )
        transientDialer.use {
            val sock = it.dial("flaky-dns.example.test", 443, "http_connect") as FakeSocket
            assertEquals("1.1.1.1", sock.connectedTarget?.hostAddress)
            assertEquals(2, transientAttempts.get())
        }
        activeSockets.clear()

        // 2) Active network handle switch recovers on single retry even after stale-network NXDOMAIN
        val switchAttempts = AtomicInteger(0)
        val currentNet = AtomicReference<DialNetwork>()
        lateinit var net2: FakeDialNetwork
        val net1 = FakeDialNetwork(100L) {
            switchAttempts.incrementAndGet()
            currentNet.set(net2) // simulate Wi-Fi -> Cellular / VPN handover mid-lookup
            throw UnknownHostException("No address associated with hostname")
        }
        net2 = FakeDialNetwork(200L) {
            switchAttempts.incrementAndGet()
            arrayOf(ip("8.8.8.8"))
        }
        currentNet.set(net1)
        val switchDialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { currentNet.get() },
            socketFactory = { FakeSocket { _, _, _, _ -> } },
            localIpsOverride = emptySet(),
            dnsRetryBackoffMs = 10L,
            dnsRetryMinRemainingMs = 500L,
            totalDialDeadlineMs = 3_000L,
        )
        switchDialer.use {
            val sock = it.dial("handover.example.test", 443, "http_forward") as FakeSocket
            assertEquals("8.8.8.8", sock.connectedTarget?.hostAddress)
            assertEquals(2, switchAttempts.get())
        }
        activeSockets.clear()

        // 3) Stable EAI_NONAME NXDOMAIN on unchanged network fails fast with 1 resolution (no retry)
        val nxAttempts = AtomicInteger(0)
        val stableNet = FakeDialNetwork(300L) {
            nxAttempts.incrementAndGet()
            throw UnknownHostException("android_getaddrinfo failed: EAI_NONAME (No address associated with hostname)")
        }
        val nxDialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { stableNet },
            socketFactory = { FakeSocket { _, _, _, _ -> } },
            localIpsOverride = emptySet(),
            dnsRetryBackoffMs = 500L, // deliberately long so any retry would be immediately caught
            dnsRetryMinRemainingMs = 500L,
            totalDialDeadlineMs = 3_000L,
        )
        nxDialer.use {
            val startMs = System.currentTimeMillis()
            try {
                it.dial("nonexistent.invalid", 443, "http_connect")
                fail("Expected ProxyDialException(DNS_FAILED)")
            } catch (e: ProxyDialException) {
                val elapsedMs = System.currentTimeMillis() - startMs
                assertEquals(DialFailureKind.DNS_FAILED, e.kind)
                assertEquals("Stable NXDOMAIN must NOT retry DNS", 1, nxAttempts.get())
                assertTrue("Stable NXDOMAIN must not sleep backoff (took ${elapsedMs}ms)", elapsedMs < 200L)
                assertEquals(0x04, e.kind.socks5Reply)
                val httpResp = renderHttpFailure(e)
                assertTrue(httpResp.startsWith("HTTP/1.1 502 Bad Gateway\r\n"))
                assertTrue(httpResp.contains("X-Aegis-Proxy-Error: dns_failed\r\n"))
            }
        }
    }

    @Test
    fun mixedBatchWithLoopbackLocalInterfaceOrAegisTunRejectsEntireBatchWithZeroConnects() {
        val localNicIp = ip("192.168.50.42")
        val localIps = setOf(IpBytesKey(localNicIp.address))
        val batches = listOf(
            // Mixed public + loopback
            arrayOf(ip("1.1.1.1"), ip("127.0.0.1")),
            // Mixed public + local device interface IP
            arrayOf(ip("1.1.1.1"), localNicIp),
            // Mixed public + AegisBox internal TUN subnet (10.88.0.0/24)
            arrayOf(ip("1.1.1.1"), ip("10.88.0.1")),
            // Disallowed IP placed AFTER the 8-candidate cap must still reject the entire batch
            arrayOf(
                ip("198.51.100.1"),
                ip("198.51.100.2"),
                ip("198.51.100.3"),
                ip("198.51.100.4"),
                ip("198.51.100.5"),
                ip("198.51.100.6"),
                ip("198.51.100.7"),
                ip("198.51.100.8"),
                ip("10.88.0.2"),
            ),
        )

        for (addrs in batches) {
            val running = AtomicBoolean(true)
            val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
            val connectCalls = AtomicInteger(0)
            val dialer = AegisVpnProxyDialer(
                running = running,
                activeSockets = activeSockets,
                activeNetworkProvider = { FakeDialNetwork(42L) { addrs } },
                socketFactory = {
                    FakeSocket { _, _, _, _ -> connectCalls.incrementAndGet() }
                },
                localIpsOverride = localIps,
            )
            dialer.use {
                try {
                    it.dial("rebind.example.test", 443, "http_connect")
                    fail("Expected POLICY_BLOCKED for batch ${addrs.map { a -> a.hostAddress }}")
                } catch (e: ProxyDialException) {
                    assertEquals(DialFailureKind.POLICY_BLOCKED, e.kind)
                    assertEquals(0, connectCalls.get())
                    assertEquals(0x02, e.kind.socks5Reply)
                    val httpResp = renderHttpFailure(e)
                    assertTrue(httpResp.startsWith("HTTP/1.1 403 Forbidden\r\n"))
                    assertTrue(httpResp.contains("X-Aegis-Proxy-Error: policy_blocked\r\n"))
                }
            }
        }
    }

    @Test
    fun connectRefusedMapsTo502ConnectRefusedAndSocks50x05AndRespectsPrecedence() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val refusedIp = ip("198.51.100.20")
        val timeoutIp = ip("203.0.113.20")
        val logs = CopyOnWriteArrayList<String>()

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { FakeDialNetwork(50L) { arrayOf(refusedIp, timeoutIp) } },
            socketFactory = {
                FakeSocket { _, addr, _, _ ->
                    if (addr == refusedIp) throw ConnectException("Connection refused")
                    throw SocketTimeoutException("connect timed out")
                }
            },
            localIpsOverride = emptySet(),
            staggerDelayMs = 10L,
            perAttemptConnectTimeoutMs = 200L,
            totalDialDeadlineMs = 1_000L,
            failureLogger = { logs.add(it) },
        )

        dialer.use {
            try {
                it.dial("secret-host.internal.example", 8443, "http_connect")
                fail("Expected ProxyDialException(CONNECT_REFUSED)")
            } catch (e: ProxyDialException) {
                assertEquals(DialFailureKind.CONNECT_REFUSED, e.kind)
                assertEquals(0x05, e.kind.socks5Reply)
                val httpResp = renderHttpFailure(e)
                assertTrue(httpResp.startsWith("HTTP/1.1 502 Bad Gateway\r\n"))
                assertTrue(httpResp.contains("X-Aegis-Proxy-Error: connect_refused\r\n"))
            }
        }

        // Verify redacted diagnostic log contains ONLY safe fields (zero hostnames or IPs)
        assertEquals(1, logs.size)
        val logLine = logs[0]
        assertTrue(logLine.contains("protocol=http_connect"))
        assertTrue(logLine.contains("port=8443"))
        assertTrue(logLine.contains("kind=connect_refused"))
        assertTrue(logLine.contains("attempts=2"))
        assertTrue(logLine.contains("elapsedMs="))
        assertFalse("Log must NEVER contain hostname", logLine.contains("secret-host"))
        assertFalse("Log must NEVER contain resolved IP", logLine.contains("198.51.100.20"))
        assertFalse("Log must NEVER contain resolved IP", logLine.contains("203.0.113.20"))

        // Verify exception classification & full DialFailureKind mapping / precedence
        assertEquals(DialFailureKind.HOST_UNREACHABLE, AegisVpnProxyDialer.classifyConnectError(NoRouteToHostException("No route to host")))
        assertEquals(DialFailureKind.NET_UNREACHABLE, AegisVpnProxyDialer.classifyConnectError(SocketException("Network is unreachable")))
        assertEquals(DialFailureKind.CONNECT_TIMEOUT, AegisVpnProxyDialer.classifyConnectError(ConnectException("connect failed: ETIMEDOUT")))
        assertEquals(DialFailureKind.IO_ERROR, AegisVpnProxyDialer.classifyConnectError(IOException("Broken pipe")))
        assertEquals(0x04, DialFailureKind.HOST_UNREACHABLE.socks5Reply)
        assertEquals(0x03, DialFailureKind.NET_UNREACHABLE.socks5Reply)
        assertEquals(0x01, DialFailureKind.IO_ERROR.socks5Reply)
        assertEquals(
            DialFailureKind.POLICY_BLOCKED,
            AegisVpnProxyDialer.pickHigherPrecedence(DialFailureKind.CONNECT_REFUSED, DialFailureKind.POLICY_BLOCKED),
        )
        assertEquals(
            DialFailureKind.CONNECT_REFUSED,
            AegisVpnProxyDialer.pickHigherPrecedence(DialFailureKind.CONNECT_TIMEOUT, DialFailureKind.CONNECT_REFUSED),
        )
        assertEquals(
            DialFailureKind.HOST_UNREACHABLE,
            AegisVpnProxyDialer.pickHigherPrecedence(DialFailureKind.NET_UNREACHABLE, DialFailureKind.HOST_UNREACHABLE),
        )
    }

    @Test
    fun closeCancelsInFlightDialImmediatelyWithProxyStopped503AndClosesSockets() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val ips = arrayOf(ip("198.51.100.30"), ip("203.0.113.30"))
        val created = CopyOnWriteArrayList<FakeSocket>()
        val started = CountDownLatch(2)

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { FakeDialNetwork(60L) { ips } },
            socketFactory = {
                FakeSocket { sock, _, _, timeout ->
                    started.countDown()
                    val aborted = sock.awaitUntilClosedOrTimeout(timeout.toLong())
                    if (aborted) throw SocketException("Socket closed")
                    throw SocketTimeoutException("connect timed out")
                }.also { created.add(it) }
            },
            localIpsOverride = emptySet(),
            staggerDelayMs = 20L,
            perAttemptConnectTimeoutMs = 5_000L,
            totalDialDeadlineMs = 10_000L,
            failureLogger = null, // also verifies default Log.w path never crashes on pure JVM
        )

        val exec = Executors.newSingleThreadExecutor()
        try {
            val startMs = System.currentTimeMillis()
            val future = exec.submit(Callable<ProxyDialException?> {
                try {
                    dialer.dial("cancel.example.test", 443, "http_connect")
                    null
                } catch (e: ProxyDialException) {
                    e
                }
            })
            assertTrue("Both concurrent dial attempts should be in-flight", started.await(1, TimeUnit.SECONDS))
            running.set(false)
            dialer.close()

            val ex = future.get(1, TimeUnit.SECONDS)
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Expected ProxyDialException on close()", ex != null)
            assertEquals(DialFailureKind.PROXY_STOPPED, ex!!.kind)
            assertEquals(0x01, ex.kind.socks5Reply)
            assertTrue("close() must abort in-flight dial immediately (took ${elapsedMs}ms)", elapsedMs < 500L)
            val httpResp = renderHttpFailure(ex)
            assertTrue(httpResp.startsWith("HTTP/1.1 503 Service Unavailable\r\n"))
            assertTrue(httpResp.contains("X-Aegis-Proxy-Error: proxy_stopped\r\n"))
            assertTrue("Every in-flight socket must be closed", created.all { s -> s.isClosed })
            assertTrue("activeSockets must be drained after close()", activeSockets.isEmpty())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun saturatedGlobalRaceSemaphoreDegradesGracefullyWithoutDeadlock() {
        val running = AtomicBoolean(true)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val firstIp = ip("198.51.100.40")
        val secondIp = ip("203.0.113.40")
        val zeroPermits = Semaphore(0) // simulate 100% exhausted global race semaphore

        val dialer = AegisVpnProxyDialer(
            running = running,
            activeSockets = activeSockets,
            activeNetworkProvider = { FakeDialNetwork(70L) { arrayOf(firstIp, secondIp) } },
            socketFactory = {
                FakeSocket { _, addr, _, _ ->
                    if (addr == firstIp) throw ConnectException("Connection refused")
                }
            },
            localIpsOverride = emptySet(),
            staggerDelayMs = 10L,
            perAttemptConnectTimeoutMs = 500L,
            totalDialDeadlineMs = 2_000L,
            racePermits = zeroPermits,
        )

        dialer.use {
            val winner = it.dial("saturated.example.test", 443, "http_connect") as FakeSocket
            assertEquals(secondIp, winner.connectedTarget)
            assertEquals("Zero permits must remain unchanged", 0, zeroPermits.availablePermits())
        }
    }
}
