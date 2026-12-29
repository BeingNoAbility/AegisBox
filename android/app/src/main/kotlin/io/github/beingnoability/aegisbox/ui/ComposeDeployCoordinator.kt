package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.DaemonGateway
import io.github.beingnoability.aegisbox.core.OciComposeParser
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciRefAndSecurity
import io.github.beingnoability.aegisbox.core.ProgressEvent
import io.github.beingnoability.aegisbox.core.SecretVault
import io.github.beingnoability.aegisbox.core.VaultStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

data class ComposeDeployOutcome(
    val stackName: String,
    val podId: String,
    val serviceCount: Int,
    val warningCount: Int,
    val containerIds: List<Int>,
)

/**
 * Pure-Kotlin injectable coordinator for multi-service `compose.yaml` Pod deployments:
 * - Fail-closed duplicate-Pod guard & `depends_on: service_healthy` pre-validation.
 * - Image cache lookup + on-demand pull via injectable [imagePuller].
 * - Missing Named Volume allocation + formatting (tracked for rollback).
 * - Topological startup order honoring `service_healthy` polling.
 * - Atomic `NonCancellable` rollback of Pod, created containers, Keystore secrets, and
 *   newly allocated unreferenced volumes on ANY error or coroutine cancellation.
 */
class ComposeDeployCoordinator(
    private val daemon: DaemonGateway,
    private val vault: VaultStore,
    private val secrets: SecretVault,
    private val imagePuller: suspend (imageRef: String, onProgress: (ProgressEvent) -> Unit) -> OciImageRecord,
    private val dnsPortProvider: () -> Int,
    private val proxyUrlProvider: () -> String?,
    private val netRelayProvider: () -> Pair<String, String>?,
    private val healthPollIntervalMs: Long = 1000L,
) {
    suspend fun deploy(
        yamlText: String,
        onProgress: (ProgressEvent) -> Unit = {},
    ): ComposeDeployOutcome {
        val createdContainerIds = mutableListOf<Int>()
        val createdVolumes = mutableListOf<String>()
        var podCreatedId: String? = null

        try {
            onProgress(ProgressEvent.ValidatingCompose)
            val stack = OciComposeParser.parse(yamlText)

            // Fail-Closed: refuse silently overwriting an existing Pod
            val podAlreadyExists = vault.listOciPods().any { it.podId == stack.podId } ||
                vault.listOciContainers().any { it.podId == stack.podId } ||
                runCatching { daemon.listPods().any { it.podId == stack.podId } }.getOrDefault(false)
            if (podAlreadyExists) {
                throw IllegalStateException(
                    "Pod '${stack.podId}' already exists — delete the existing Pod first before redeploying."
                )
            }

            // 1. Ensure all required OCI images are cached locally first
            val cachedByRef = vault.listOciImages().associateBy { it.reference }.toMutableMap()
            val resolvedImages = HashMap<String, OciImageRecord>()
            for (svc in stack.services) {
                coroutineContext.ensureActive()
                val canonical = OciRefAndSecurity.parseImageRef(svc.image).canonicalName
                val existingImg = cachedByRef[svc.image] ?: cachedByRef[canonical]
                val img = if (existingImg != null) {
                    existingImg
                } else {
                    onProgress(ProgressEvent.ComposePullingImage(svc.serviceName, svc.image))
                    val pulled = imagePuller(svc.image) { p ->
                        onProgress(ProgressEvent.ComposePullingImage(svc.serviceName, svc.image, p))
                    }
                    cachedByRef[pulled.reference] = pulled
                    pulled
                }
                resolvedImages[svc.serviceName] = img
            }

            // 2. Pre-validate that every `depends_on: service_healthy` target has a HEALTHCHECK
            val effectiveHealthchecks = stack.services.associate { svc ->
                val img = resolvedImages.getValue(svc.serviceName)
                svc.serviceName to (svc.healthcheck ?: img.healthcheck)
            }
            for (svc in stack.services) {
                for (dep in svc.dependsOn) {
                    if (dep.requireHealthy && effectiveHealthchecks[dep.serviceName] == null) {
                        throw IllegalArgumentException(
                            "Service '${svc.serviceName}' requires '${dep.serviceName}' (condition: service_healthy), " +
                                "but '${dep.serviceName}' defines neither a YAML healthcheck nor an image HEALTHCHECK."
                        )
                    }
                }
            }

            // 3. Allocate & format missing Named Volumes
            val existingVols = vault.listOciVolumes().map { it.name }.toMutableSet()
            for (volName in stack.declaredVolumes) {
                coroutineContext.ensureActive()
                if (volName !in existingVols) {
                    onProgress(ProgressEvent.CreatingVolume(volName))
                    val vol = vault.allocateNamedVolume(volName, 1)
                    createdVolumes.add(vol.name)
                    daemon.formatVolume(vol.name, vol.imagePath)
                    existingVols.add(volName)
                }
            }

            // 4. Create fresh shared Pod NetNS
            val relay = netRelayProvider()
            val proxyUrl = proxyUrlProvider()
            val dnsPort = dnsPortProvider()
            onProgress(ProgressEvent.CreatingPod(stack.podId))
            daemon.createPod(
                podId = stack.podId,
                name = stack.stackName,
                dnsPort = dnsPort,
                proxyUrl = proxyUrl,
                netRelaySockPath = relay?.first,
                netRelayToken = relay?.second,
            )
            podCreatedId = stack.podId

            // 5. Provision & start each service in topological order (honoring service_healthy!)
            val startedBySvc = HashMap<String, Int>()
            val totalSvcs = stack.services.size
            for ((svcIndex, svc) in stack.services.withIndex()) {
                coroutineContext.ensureActive()
                for (dep in svc.dependsOn) {
                    if (dep.requireHealthy) {
                        val depId = startedBySvc[dep.serviceName]
                            ?: throw IllegalStateException("Missing started dependency '${dep.serviceName}'")
                        val depHc = effectiveHealthchecks[dep.serviceName]
                        val maxWaitSecs = if (depHc != null) {
                            maxOf(60, depHc.startPeriodSecs + depHc.intervalSecs * depHc.retries + 15)
                                .coerceAtMost(600)
                        } else {
                            60
                        }
                        onProgress(ProgressEvent.WaitingServiceHealthy(dep.serviceName, maxWaitSecs))
                        var healthy = false
                        for (tick in 0 until maxWaitSecs) {
                            coroutineContext.ensureActive()
                            val st = daemon.listInstances().firstOrNull { it.id == depId }
                            if (st == null || st.state == "Stopped") {
                                throw IllegalStateException(
                                    "Dependency '${dep.serviceName}' exited before becoming healthy"
                                )
                            }
                            if (st.ociHealthStatus == "healthy") {
                                healthy = true
                                break
                            }
                            if (st.ociHealthStatus == "unhealthy") {
                                throw IllegalStateException(
                                    "Dependency '${dep.serviceName}' became unhealthy (failing streak: ${st.ociHealthFailingStreak})"
                                )
                            }
                            if (tick + 1 < maxWaitSecs) delay(healthPollIntervalMs)
                        }
                        if (!healthy) {
                            throw IllegalStateException(
                                "Timed out waiting for '${dep.serviceName}' to become healthy (${maxWaitSecs}s)"
                            )
                        }
                    }
                }

                val img = resolvedImages.getValue(svc.serviceName)
                val mergedPlainEnv = mergeBaseAndOverrideEnv(img.env, svc.plainEnv, svc.secretEnv.keys)
                val ctName = "${stack.stackName}-${svc.serviceName}".take(48)
                val cfg = vault.allocateOciContainer(
                    name = ctName,
                    image = img,
                    sizeGb = 2,
                    networkMode = "isolated_net_ns",
                    ports = svc.ports,
                    volumes = svc.volumes,
                    overrideCmd = svc.cmdOverride,
                    overrideEntrypoint = svc.entrypointOverride,
                    customEnv = mergedPlainEnv,
                    secretEnvKeys = svc.secretEnv.keys.toList(),
                    workingDir = svc.workingDir,
                    user = svc.user,
                    memoryLimitMb = svc.memoryLimitMb,
                    powerProfile = "server",
                    restartPolicy = svc.restartPolicy,
                    podId = stack.podId,
                    serviceName = svc.serviceName,
                    healthcheck = effectiveHealthchecks[svc.serviceName],
                )
                createdContainerIds.add(cfg.id)
                if (svc.secretEnv.isNotEmpty()) {
                    secrets.setContainerSecrets(cfg.id, svc.secretEnv)
                }
                onProgress(ProgressEvent.DeployingService(svc.serviceName, svcIndex + 1, totalSvcs, starting = false))
                daemon.formatExt4(cfg.imagePath, cfg.name, reservedBlocksPct = 0)
                val layerPairs = img.layerDigests.map { dig ->
                    val bf = vault.ociBlobFile(dig)
                    if (!bf.exists()) throw IllegalStateException("Missing cached OCI blob $dig")
                    dig to bf.absolutePath
                }
                daemon.applyOciLayers(cfg.imagePath, layerPairs, cfg.id, cfg.ociUidBase)

                onProgress(ProgressEvent.DeployingService(svc.serviceName, svcIndex + 1, totalSvcs, starting = true))
                val resolvedEnv = secrets.resolveContainerEnv(cfg)
                daemon.startOciContainer(
                    cfg = cfg,
                    dnsPort = dnsPort,
                    proxyUrl = proxyUrl,
                    vaultMgr = vault,
                    resolvedEnv = resolvedEnv,
                    netRelaySockPath = relay?.first,
                    netRelayToken = relay?.second,
                )
                startedBySvc[svc.serviceName] = cfg.id
            }

            vault.saveOrReplaceOciPod(
                OciPodRecord(
                    podId = stack.podId,
                    name = stack.stackName,
                    memberIds = createdContainerIds.toList(),
                )
            )
            return ComposeDeployOutcome(
                stackName = stack.stackName,
                podId = stack.podId,
                serviceCount = stack.services.size,
                warningCount = stack.warnings.size,
                containerIds = createdContainerIds.toList(),
            )
        } catch (t: Throwable) {
            if (t is Error && t !is AssertionError) throw t
            withContext(NonCancellable) {
                podCreatedId?.let { runCatching { daemon.stopPod(it) } }
                for (cid in createdContainerIds) {
                    runCatching { daemon.stopInstance(cid) }
                    runCatching { secrets.deleteContainerSecrets(cid) }
                    runCatching { vault.deleteOciContainerFiles(cid) }
                }
                val stillReferenced = vault.listOciContainers()
                    .flatMap { it.volumes }
                    .map { it.volumeName }
                    .toSet()
                for (vname in createdVolumes) {
                    if (vname !in stillReferenced) {
                        runCatching { vault.deleteNamedVolume(vname) }
                    }
                }
            }
            throw t
        }
    }

    internal fun mergeBaseAndOverrideEnv(
        baseEnv: List<String>,
        overridePlainEnv: List<String>,
        secretKeys: Set<String>,
    ): List<String> {
        val merged = LinkedHashMap<String, String>()
        for (kv in baseEnv) {
            val eq = kv.indexOf('=')
            if (eq > 0) merged[kv.substring(0, eq)] = kv.substring(eq + 1)
        }
        for (kv in overridePlainEnv) {
            val eq = kv.indexOf('=')
            if (eq > 0) merged[kv.substring(0, eq)] = kv.substring(eq + 1)
        }
        for (sk in secretKeys) {
            merged.remove(sk)
        }
        return merged.entries.map { "${it.key}=${it.value}" }
    }
}
