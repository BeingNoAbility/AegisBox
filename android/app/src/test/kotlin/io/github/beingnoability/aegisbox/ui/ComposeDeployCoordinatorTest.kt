package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.BackupManifestDto
import io.github.beingnoability.aegisbox.core.DaemonExecResult
import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.DistroSpec
import io.github.beingnoability.aegisbox.core.ExchangeExportResult
import io.github.beingnoability.aegisbox.core.ExchangeFileEntry
import io.github.beingnoability.aegisbox.core.ExecStreamHandle
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.LivePodStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciHealthCheckConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciSecretStore
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import io.github.beingnoability.aegisbox.core.PtyHandle
import io.github.beingnoability.aegisbox.core.RegistryCredSummary
import io.github.beingnoability.aegisbox.core.SecretVault
import io.github.beingnoability.aegisbox.core.StorageOpResultDto
import io.github.beingnoability.aegisbox.core.VaultManager
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class ComposeDeployCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSecretVault : SecretVault {
        val containerSecrets = LinkedHashMap<Int, Map<String, String>>()

        override fun resolveContainerEnv(cfg: OciContainerConfig): List<String> =
            OciSecretStore.resolveEnvWithSecretsFailClosed(cfg, containerSecrets[cfg.id].orEmpty())

        override fun getContainerSecrets(containerId: Int): Map<String, String> =
            containerSecrets[containerId].orEmpty()

        override fun setContainerSecrets(containerId: Int, secrets: Map<String, String>) {
            containerSecrets[containerId] = secrets
        }

        override fun deleteContainerSecrets(containerId: Int) {
            containerSecrets.remove(containerId)
        }

        override fun listRegistryCredentials(): List<RegistryCredSummary> = emptyList()
        override fun getRegistryCredential(host: String, effectivePort: Int): Pair<String, String>? = null
        override fun saveRegistryCredential(rawHost: String, username: String, password: String): String = rawHost
        override fun deleteRegistryCredential(hostPortKey: String) {}
    }

    private class FakeDaemonGateway : DaemonGateway {
        override var isConnected: Boolean = true
        val startOrder = mutableListOf<String>()
        val createdPods = mutableListOf<String>()
        val stoppedPods = mutableListOf<String>()
        val stoppedInstances = mutableListOf<Int>()
        val formattedVolumes = mutableListOf<String>()
        val liveInstances = LinkedHashMap<Int, LiveInstanceStatus>()
        val livePods = LinkedHashMap<String, LivePodStatus>()

        var failOnStartService: String? = null
        var onListInstancesHook: ((Int) -> Unit)? = null
        private var listCallCount = 0

        override fun listInstances(): List<LiveInstanceStatus> {
            listCallCount++
            onListInstancesHook?.invoke(listCallCount)
            return liveInstances.values.toList()
        }

        override fun createPod(
            podId: String,
            name: String,
            dnsPort: Int,
            proxyUrl: String?,
            netRelaySockPath: String?,
            netRelayToken: String?,
        ): LivePodStatus {
            createdPods.add(podId)
            val status = LivePodStatus(podId, name, 1000, emptyList(), emptyList(), true)
            livePods[podId] = status
            return status
        }

        override fun stopPod(podId: String) {
            stoppedPods.add(podId)
            livePods.remove(podId)
        }

        override fun listPods(): List<LivePodStatus> = livePods.values.toList()
        override fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int) {}
        override fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
        override fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int): StorageOpResultDto = StorageOpResultDto()
        override fun trimInstanceOffline(id: Int, imagePath: String): StorageOpResultDto = StorageOpResultDto()
        override fun trimOciVolume(volumeName: String, volumeImagePath: String): StorageOpResultDto = StorageOpResultDto()
        override fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int) {}
        override fun formatVolume(volumeName: String, volumeImagePath: String) {
            formattedVolumes.add(volumeName)
        }

        override fun startOciContainer(
            cfg: OciContainerConfig,
            dnsPort: Int,
            proxyUrl: String?,
            vaultMgr: VaultStore,
            resolvedEnv: List<String>,
            netRelaySockPath: String?,
            netRelayToken: String?,
            timezone: String?,
            tzPosix: String?,
        ) {
            val svc = cfg.serviceName ?: cfg.name
            if (failOnStartService == svc) {
                throw IllegalStateException("Simulated daemon start failure on '$svc'")
            }
            startOrder.add(svc)
            liveInstances[cfg.id] = LiveInstanceStatus(
                id = cfg.id,
                name = cfg.name,
                state = "Running",
                laneAUid = 8000 + cfg.id,
                securityTier = "L3LandlockV6",
                leaderPid = 5000 + cfg.id,
                taskCount = 1,
                memoryBytes = 4096L,
                isOci = true,
                ociPodId = cfg.podId,
                ociServiceName = cfg.serviceName,
                ociHealthStatus = if (cfg.healthcheck != null) "starting" else null,
            )
        }

        override fun stopInstance(id: Int) {
            stoppedInstances.add(id)
            liveInstances.remove(id)
        }

        // Unused gateway methods for Compose tests
        override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
        override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
        override fun probeRawJson(): String = "{}"
        override fun updateNetRelay(sockPath: String?, token: String?) {}
        override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {}
        override fun startInstance(cfg: InstanceConfig, dnsPort: Int, audioToken: String?, driverOverlayDir: String?, sudoToken: String?, proxyUrl: String?, ociCtlToken: String?, timezone: String?, tzPosix: String?, netRelaySockPath: String?, netRelayToken: String?, publishedPorts: List<OciPortConfig>) {}
        override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
        override fun updateInstanceLocale(id: Int, locale: String?): Boolean = true
        override fun setPowerProfile(id: Int, profile: String) {}
        override fun exportBackupToStream(cfg: InstanceConfig, output: OutputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
        override fun importBackupFromStream(imagePath: String, input: InputStream, onBytes: (Long) -> Unit): BackupManifestDto = BackupManifestDto()
        override fun createCheckpoint(deltaPath: String, label: String) {}
        override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {}
        override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String): String = ""
        override fun listExchangeFiles(id: Int): List<ExchangeFileEntry> = emptyList()
        override fun exportExchangeFileToStream(id: Int, guestFilename: String, out: OutputStream, onProgress: (Long) -> Unit): ExchangeExportResult = ExchangeExportResult(guestFilename, 0L)
        override fun launchPresenter(id: Int, displaySockPath: String, width: Int, height: Int, token: String, testPattern: Boolean, refreshHz: Int, dpi: Int): String = ""
        override fun stopPresenter(id: Int) {}
        override fun freezeInstance(id: Int) {}
        override fun thawInstance(id: Int) {}
        override fun trimInstance(id: Int): StorageOpResultDto = StorageOpResultDto()
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult = DaemonExecResult(0, "", "")
        override fun openExecStream(id: Int, laneB: Boolean, argv: List<String>, cwd: String, exclusive: Boolean, onLine: (String, Boolean) -> Unit, onExit: (Int) -> Unit): ExecStreamHandle = throw UnsupportedOperationException()
        override fun refreshXlorieXkb(id: Int): Boolean = false
        override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle = throw UnsupportedOperationException()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }

    private fun seedCachedImage(vault: VaultManager, ref: String, hexSeed: Char, hc: OciHealthCheckConfig? = null): OciImageRecord {
        val hex = hexSeed.toString().repeat(64)
        File(vault.ociBlobsDir, hex).writeText("fake-layer-$ref")
        val rec = OciImageRecord(
            id = "img_$hexSeed",
            reference = ref,
            arch = "arm64",
            configDigest = "sha256:$hex",
            layerDigests = listOf("sha256:$hex"),
            entrypoint = emptyList(),
            cmd = listOf("/bin/server"),
            env = listOf("BASE=1"),
            workingDir = "/",
            user = "",
            exposedPorts = emptyList(),
            totalBytes = 1024L,
            healthcheck = hc,
        )
        vault.saveOrReplaceOciImage(rec)
        return rec
    }

    private val twoServiceYaml = """
        name: shop
        services:
          web:
            image: nginx:alpine
            ports: ["18080:80"]
            environment:
              API_SECRET_TOKEN: top_secret
              APP_ENV: prod
            depends_on:
              cache:
                condition: service_healthy
          cache:
            image: redis:7-alpine
            volumes: ["cache_data:/data"]
            healthcheck:
              test: ["CMD", "redis-cli", "ping"]
              interval: 5s
              timeout: 2s
              retries: 3
        volumes:
          cache_data:
    """.trimIndent()

    @Test
    fun deploysServicesInTopologicalOrderWaitingForServiceHealthy() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f1"), tempFolder.newFolder("c1"))
        val daemon = FakeDaemonGateway()
        val secrets = FakeSecretVault()
        seedCachedImage(vault, "redis:7-alpine", 'a')
        seedCachedImage(vault, "nginx:alpine", 'b')

        // Transition cache from "starting" -> "healthy" on the 3rd health poll
        daemon.onListInstancesHook = { calls ->
            if (calls >= 3) {
                daemon.liveInstances.values.firstOrNull { it.ociServiceName == "cache" }?.let { st ->
                    daemon.liveInstances[st.id] = st.copy(ociHealthStatus = "healthy")
                }
            }
        }

        val coordinator = ComposeDeployCoordinator(
            daemon = daemon,
            vault = vault,
            secrets = secrets,
            imagePuller = { ref, _ -> fail("Unexpected pull for cached $ref"); error("unreachable") },
            dnsPortProvider = { 53000 },
            proxyUrlProvider = { "http://aegis:pw@127.0.0.1:41000" },
            netRelayProvider = { "/run/net_relay.sock" to "tok" },
            healthPollIntervalMs = 10L,
        )

        val outcome = coordinator.deploy(twoServiceYaml)
        assertEquals("shop", outcome.stackName)
        assertEquals("pod_shop", outcome.podId)
        assertEquals(2, outcome.serviceCount)
        assertEquals(listOf("cache", "web"), daemon.startOrder)
        assertEquals(listOf("cache_data"), daemon.formattedVolumes)
        assertEquals(1, vault.listOciPods().size)
        // Secret routed strictly to Keystore, NEVER plaintext!
        val webCfg = vault.listOciContainers().first { it.serviceName == "web" }
        assertTrue(webCfg.env.none { it.startsWith("API_SECRET_TOKEN=") })
        assertEquals(mapOf("API_SECRET_TOKEN" to "top_secret"), secrets.getContainerSecrets(webCfg.id))
    }

    @Test
    fun pullsMissingImagesAutomaticallyWhenNotInCache() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f2"), tempFolder.newFolder("c2"))
        val daemon = FakeDaemonGateway()
        val secrets = FakeSecretVault()
        val pulledRefs = mutableListOf<String>()

        daemon.onListInstancesHook = {
            daemon.liveInstances.values.forEach { st ->
                if (st.ociHealthStatus == "starting") daemon.liveInstances[st.id] = st.copy(ociHealthStatus = "healthy")
            }
        }

        val coordinator = ComposeDeployCoordinator(
            daemon = daemon,
            vault = vault,
            secrets = secrets,
            imagePuller = { ref, _ ->
                pulledRefs.add(ref)
                seedCachedImage(vault, ref, if (ref.contains("redis")) 'c' else 'd')
            },
            dnsPortProvider = { 53000 },
            proxyUrlProvider = { null },
            netRelayProvider = { null },
            healthPollIntervalMs = 1L,
        )

        coordinator.deploy(twoServiceYaml)
        assertEquals(listOf("redis:7-alpine", "nginx:alpine"), pulledRefs)
    }

    @Test
    fun rejectsServiceHealthyDependencyWithoutAnyHealthcheckPreFlight() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f3"), tempFolder.newFolder("c3"))
        val daemon = FakeDaemonGateway()
        val secrets = FakeSecretVault()
        seedCachedImage(vault, "redis:7-alpine", 'a', hc = null)
        seedCachedImage(vault, "nginx:alpine", 'b', hc = null)

        val badYaml = """
            name: nohc
            services:
              web:
                image: nginx:alpine
                depends_on:
                  cache:
                    condition: service_healthy
              cache:
                image: redis:7-alpine
        """.trimIndent()

        val coordinator = ComposeDeployCoordinator(
            daemon, vault, secrets,
            imagePuller = { _, _ -> error("no pull") },
            dnsPortProvider = { 53000 }, proxyUrlProvider = { null }, netRelayProvider = { null },
        )

        try {
            coordinator.deploy(badYaml)
            fail("Expected pre-flight rejection when dependency lacks HEALTHCHECK")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("HEALTHCHECK"))
            assertTrue(daemon.createdPods.isEmpty())
        }
    }

    @Test
    fun rollsBackPodContainersSecretsAndNewVolumesWhenMidDeployFails() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f4"), tempFolder.newFolder("c4"))
        val daemon = FakeDaemonGateway().apply { failOnStartService = "web" }
        val secrets = FakeSecretVault()
        seedCachedImage(vault, "redis:7-alpine", 'a')
        seedCachedImage(vault, "nginx:alpine", 'b')

        daemon.onListInstancesHook = {
            daemon.liveInstances.values.forEach { st ->
                if (st.ociHealthStatus == "starting") daemon.liveInstances[st.id] = st.copy(ociHealthStatus = "healthy")
            }
        }

        val coordinator = ComposeDeployCoordinator(
            daemon, vault, secrets,
            imagePuller = { _, _ -> error("no pull") },
            dnsPortProvider = { 53000 }, proxyUrlProvider = { null }, netRelayProvider = { null },
            healthPollIntervalMs = 1L,
        )

        try {
            coordinator.deploy(twoServiceYaml)
            fail("Expected simulated failure on web")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Simulated daemon start failure"))
        }

        // Everything created mid-flight MUST be rolled back cleanly!
        assertEquals(listOf("pod_shop"), daemon.stoppedPods)
        assertTrue("Expected created containers stopped", daemon.stoppedInstances.size == 2)
        assertTrue("Expected zero residual containers", vault.listOciContainers().isEmpty())
        assertTrue("Expected zero residual pods", vault.listOciPods().isEmpty())
        assertTrue("Expected zero residual secrets", secrets.containerSecrets.isEmpty())
        assertTrue("Expected newly created volume rolled back", vault.listOciVolumes().isEmpty())
    }

    @Test
    fun rollsBackCleanlyWhenDependencyBecomesUnhealthy() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f5"), tempFolder.newFolder("c5"))
        val daemon = FakeDaemonGateway()
        val secrets = FakeSecretVault()
        seedCachedImage(vault, "redis:7-alpine", 'a')
        seedCachedImage(vault, "nginx:alpine", 'b')

        daemon.onListInstancesHook = { calls ->
            if (calls >= 2) {
                daemon.liveInstances.values.firstOrNull { it.ociServiceName == "cache" }?.let { st ->
                    daemon.liveInstances[st.id] = st.copy(ociHealthStatus = "unhealthy", ociHealthFailingStreak = 3)
                }
            }
        }

        val coordinator = ComposeDeployCoordinator(
            daemon, vault, secrets,
            imagePuller = { _, _ -> error("no pull") },
            dnsPortProvider = { 53000 }, proxyUrlProvider = { null }, netRelayProvider = { null },
            healthPollIntervalMs = 1L,
        )

        try {
            coordinator.deploy(twoServiceYaml)
            fail("Expected failure when dependency turns unhealthy")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("unhealthy"))
        }

        assertEquals(listOf("cache"), daemon.startOrder) // web NEVER started!
        assertEquals(listOf("pod_shop"), daemon.stoppedPods)
        assertTrue(vault.listOciContainers().isEmpty())
        assertTrue(vault.listOciVolumes().isEmpty())
    }

    @Test
    fun rollsBackCleanlyOnCoroutineCancellationDuringHealthWait() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f6"), tempFolder.newFolder("c6"))
        val daemon = FakeDaemonGateway()
        val secrets = FakeSecretVault()
        seedCachedImage(vault, "redis:7-alpine", 'a')
        seedCachedImage(vault, "nginx:alpine", 'b')

        val coordinator = ComposeDeployCoordinator(
            daemon, vault, secrets,
            imagePuller = { _, _ -> error("no pull") },
            dnsPortProvider = { 53000 }, proxyUrlProvider = { null }, netRelayProvider = { null },
            healthPollIntervalMs = 100L,
        )

        val job = async { coordinator.deploy(twoServiceYaml) }
        delay(250L) // cache started and coordinator is polling health
        job.cancel(CancellationException("User cancelled"))
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }

        assertEquals(listOf("pod_shop"), daemon.stoppedPods)
        assertTrue(vault.listOciContainers().isEmpty())
        assertTrue(vault.listOciPods().isEmpty())
        assertTrue(vault.listOciVolumes().isEmpty())
    }

    @Test
    fun rejectsDuplicatePodFailClosedWithoutMutatingExistingState() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f7"), tempFolder.newFolder("c7"))
        val daemon = FakeDaemonGateway()
        val secrets = FakeSecretVault()
        vault.saveOrReplaceOciPod(OciPodRecord("pod_shop", "shop", listOf(100)))

        val coordinator = ComposeDeployCoordinator(
            daemon, vault, secrets,
            imagePuller = { _, _ -> error("no pull") },
            dnsPortProvider = { 53000 }, proxyUrlProvider = { null }, netRelayProvider = { null },
        )

        try {
            coordinator.deploy(twoServiceYaml)
            fail("Expected duplicate Pod rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("already exists"))
            assertEquals(1, vault.listOciPods().size)
            assertTrue(daemon.createdPods.isEmpty())
        }
    }

    @Test
    fun preservesPreExistingNamedVolumesDuringRollback() = runTest {
        val vault = VaultManager(tempFolder.newFolder("f8"), tempFolder.newFolder("c8"))
        val daemon = FakeDaemonGateway().apply { failOnStartService = "cache" }
        val secrets = FakeSecretVault()
        seedCachedImage(vault, "redis:7-alpine", 'a')
        seedCachedImage(vault, "nginx:alpine", 'b')
        // Pre-create cache_data BEFORE deploy
        vault.allocateNamedVolume("cache_data", 1)

        val coordinator = ComposeDeployCoordinator(
            daemon, vault, secrets,
            imagePuller = { _, _ -> error("no pull") },
            dnsPortProvider = { 53000 }, proxyUrlProvider = { null }, netRelayProvider = { null },
            healthPollIntervalMs = 1L,
        )

        try {
            coordinator.deploy(twoServiceYaml)
            fail("Expected failure")
        } catch (_: IllegalStateException) {
            // Expected
        }

        // Pre-existing user volume MUST NOT be deleted by rollback!
        assertEquals(listOf("cache_data"), vault.listOciVolumes().map { it.name })
    }
}
