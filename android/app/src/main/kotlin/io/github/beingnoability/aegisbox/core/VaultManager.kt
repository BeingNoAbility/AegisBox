package io.github.beingnoability.aegisbox.core

import android.content.Context
import java.io.File
import java.io.InputStream

/**
 * Clean thin facade implementing [VaultStore] over [VaultPaths], [InstanceVault],
 * [OciVault], and [DistroDownloader]. Every persistent file lives strictly inside
 * `/data/user/0/<pkg>/files/vault/` under the unprivileged App UID + `app_data_file` MCS label.
 */
class VaultManager(
    val paths: VaultPaths,
) : VaultStore {
    constructor(context: Context) : this(VaultPaths(context))
    constructor(filesDir: File, cacheDir: File) : this(VaultPaths(filesDir, cacheDir))

    companion object {
        val DISTRO_CATALOG: List<DistroSpec> get() = DistroDownloader.DISTRO_CATALOG

        fun computeOciUidBase(instId: Int): Int = VaultPaths.computeOciUidBase(instId)
    }

    val instanceVault: InstanceVault = InstanceVault(paths)
    val ociVault: OciVault = OciVault(paths)
    val distroDownloader: DistroDownloader = DistroDownloader(paths)

    override val vaultRoot: File get() = paths.vaultRoot
    override val instancesRoot: File get() = paths.instancesRoot
    override val driversRoot: File get() = paths.driversRoot
    override val cacheRoot: File get() = paths.cacheRoot
    override val ociCacheRoot: File get() = paths.ociCacheRoot
    override val ociBlobsDir: File get() = paths.ociBlobsDir
    override val volumesRoot: File get() = paths.volumesRoot
    override val runRoot: File get() = paths.runRoot

    override fun controlSocketPath(): String = paths.controlSocketPath()
    override fun instanceSocketDir(id: Int): File = paths.instanceSocketDir(id)
    override fun newPtySocketPath(seq: Int): String = paths.newPtySocketPath(seq)
    override fun newExecStreamSocketPath(seq: Int): String = paths.newExecStreamSocketPath(seq)
    override fun newBackupSocketPath(seq: Int): String = paths.newBackupSocketPath(seq)
    override fun newExchangeExportSocketPath(seq: Int): String = paths.newExchangeExportSocketPath(seq)
    override fun displaySocketPath(id: Int): String = paths.displaySocketPath(id)
    override fun audioSocketPath(id: Int): String = paths.audioSocketPath(id)
    override fun deltaImageFile(id: Int): File = paths.deltaImageFile(id)
    override fun ociLogFile(id: Int): File = paths.ociLogFile(id)
    override fun ociBlobFile(digest: String): File = paths.ociBlobFile(digest)
    override fun volumeImageFile(name: String): File = paths.volumeImageFile(name)
    override fun allocateOciUidBase(instId: Int): Int = VaultPaths.computeOciUidBase(instId)
    override fun newSessionToken64(): String = VaultPaths.newSessionToken64()
    override fun deviceArch(): String = VaultPaths.deviceArch()
    override fun wipeAllVaultData(): VaultWipeResult = paths.wipeAllVaultData()

    // Global settings & boot circuit breaker
    override fun getScreenOffFreezeDelaySec(): Int = instanceVault.getScreenOffFreezeDelaySec()
    override fun setScreenOffFreezeDelaySec(sec: Int) = instanceVault.setScreenOffFreezeDelaySec(sec)
    override fun getThemeMode(): String = instanceVault.getThemeMode()
    override fun setThemeMode(mode: String) = instanceVault.setThemeMode(mode)
    override fun getVaultSettings(): VaultSettings = instanceVault.getVaultSettings()
    override fun updateVaultSettings(transform: (VaultSettings) -> VaultSettings): VaultSettings =
        instanceVault.updateVaultSettings(transform)
    override fun isBootAutoStartGlobalEnabled(): Boolean = instanceVault.isBootAutoStartGlobalEnabled()
    override fun setBootAutoStartGlobalEnabled(enabled: Boolean) = instanceVault.setBootAutoStartGlobalEnabled(enabled)
    override fun recordBootAttempt(): Boolean = instanceVault.recordBootAttempt()
    override fun markBootHealthy() = instanceVault.markBootHealthy()
    override fun isBootCircuitBreakerTripped(): Boolean = instanceVault.isBootCircuitBreakerTripped()
    override fun resetBootCircuitBreaker() = instanceVault.resetBootCircuitBreaker()

    // Desktop instances & driver profiles
    override fun listConfigs(): List<InstanceConfig> = instanceVault.listConfigs()
    override fun updateInstanceGpu(id: Int, gpuMode: String, driverProfile: String) =
        instanceVault.updateInstanceGpu(id, gpuMode, driverProfile)
    override fun updateInstanceSudoPolicy(id: Int, sudoPolicy: String) =
        instanceVault.updateInstanceSudoPolicy(id, sudoPolicy)
    override fun updateInstancePowerProfile(id: Int, powerProfile: String) =
        instanceVault.updateInstancePowerProfile(id, powerProfile)
    override fun updateInstanceAutoStart(id: Int, autoStart: Boolean) =
        instanceVault.updateInstanceAutoStart(id, autoStart)
    override fun updateInstanceOciCtl(id: Int, enableOciCtl: Boolean) =
        instanceVault.updateInstanceOciCtl(id, enableOciCtl)
    override fun updateInstanceSizeGb(id: Int, newSizeGb: Int) =
        instanceVault.updateInstanceSizeGb(id, newSizeGb)
    override fun updateInstanceDesktopProfile(id: Int, desktopProfile: String) =
        instanceVault.updateInstanceDesktopProfile(id, desktopProfile)
    override fun updateInstanceMirror(
        id: Int,
        packageMirrorId: String,
        customMirrorUrl: String,
        appliedMirrorKey: String,
    ) = instanceVault.updateInstanceMirror(id, packageMirrorId, customMirrorUrl, appliedMirrorKey)
    override fun updateInstanceAppliedMirrorKey(id: Int, appliedMirrorKey: String) =
        instanceVault.updateInstanceAppliedMirrorKey(id, appliedMirrorKey)
    override fun updateInstanceSsh(id: Int, ssh: InstanceSshConfig): InstanceConfig? =
        instanceVault.updateInstanceSsh(id, ssh)
    override fun updateInstanceClipboardSync(id: Int, enabled: Boolean): InstanceConfig? =
        instanceVault.updateInstanceClipboardSync(id, enabled)
    override fun updateInstanceGuestLocale(id: Int, guestLocale: String): InstanceConfig? =
        instanceVault.updateInstanceGuestLocale(id, guestLocale)
    override fun updateInstanceNetworkMode(id: Int, networkMode: String): InstanceConfig? =
        instanceVault.updateInstanceNetworkMode(id, networkMode)
    override fun listDriverProfiles(): List<String> = instanceVault.listDriverProfiles()
    override fun driverProfileDir(profile: String): File? = instanceVault.driverProfileDir(profile)
    override fun importDriverProfile(fileName: String, input: InputStream): String =
        instanceVault.importDriverProfile(fileName, input)
    override fun deleteDriverProfile(profile: String) = instanceVault.deleteDriverProfile(profile)
    override fun officialTurnipStatus(): OfficialTurnipStatus = instanceVault.officialTurnipStatus()
    override fun isOfficialTurnipInstalled(): Boolean = instanceVault.isOfficialTurnipInstalled()
    override fun removeOfficialTurnip(): Boolean = instanceVault.removeOfficialTurnip()
    override fun resolveEffectiveDriverDir(cfg: InstanceConfig): File? = instanceVault.resolveEffectiveDriverDir(cfg)
    override fun allocateSparseInstance(
        name: String,
        distro: String,
        sizeGb: Int,
        desktopProfile: String,
        distroId: String,
        packageMirrorId: String,
        customMirrorUrl: String,
        sshEnabled: Boolean,
        guestLocale: String,
    ): InstanceConfig = instanceVault.allocateSparseInstance(
        name = name,
        distro = distro,
        sizeGb = sizeGb,
        desktopProfile = desktopProfile,
        distroId = distroId,
        packageMirrorId = packageMirrorId,
        customMirrorUrl = customMirrorUrl,
        sshEnabled = sshEnabled,
        guestLocale = guestLocale,
    )
    override fun prepareRestoreSlot(): Pair<Int, File> = instanceVault.prepareRestoreSlot()
    override fun commitRestoredSlot(id: Int, manifest: BackupManifestDto): InstanceConfig =
        instanceVault.commitRestoredSlot(id, manifest)
    override fun discardRestoreSlot(id: Int) = instanceVault.discardRestoreSlot(id)
    override fun allocateCheckpointDelta(id: Int, sizeGb: Int): File =
        instanceVault.allocateCheckpointDelta(id, sizeGb)
    override fun deleteCheckpointDelta(id: Int): Boolean = instanceVault.deleteCheckpointDelta(id)
    override fun deleteInstanceFiles(id: Int) = instanceVault.deleteInstanceFiles(id)

    // OCI images, volumes, containers, pods & mirrors
    override fun listOciImages(): List<OciImageRecord> = ociVault.listOciImages()
    override fun saveOrReplaceOciImage(record: OciImageRecord) = ociVault.saveOrReplaceOciImage(record)
    override fun deleteOciImage(id: String) = ociVault.deleteOciImage(id)
    override fun listOciVolumes(): List<OciVolumeConfig> = ociVault.listOciVolumes()
    override fun allocateNamedVolume(rawName: String, sizeGb: Int): OciVolumeConfig =
        ociVault.allocateNamedVolume(rawName, sizeGb)
    override fun updateNamedVolumeSizeGb(name: String, newSizeGb: Int) =
        ociVault.updateNamedVolumeSizeGb(name, newSizeGb)
    override fun deleteNamedVolume(name: String) = ociVault.deleteNamedVolume(name)
    override fun listOciContainers(): List<OciContainerConfig> = ociVault.listOciContainers()
    override fun allocateOciContainer(
        name: String,
        image: OciImageRecord,
        sizeGb: Int,
        networkMode: String,
        ports: List<OciPortConfig>,
        volumes: List<OciVolumeMountConfig>,
        overrideCmd: List<String>,
        overrideEntrypoint: List<String>?,
        customEnv: List<String>?,
        secretEnvKeys: List<String>,
        workingDir: String?,
        user: String?,
        memoryLimitMb: Int,
        powerProfile: String,
        restartPolicy: String,
        podId: String?,
        serviceName: String?,
        healthcheck: OciHealthCheckConfig?,
    ): OciContainerConfig = ociVault.allocateOciContainer(
        name = name,
        image = image,
        sizeGb = sizeGb,
        networkMode = networkMode,
        ports = ports,
        volumes = volumes,
        overrideCmd = overrideCmd,
        overrideEntrypoint = overrideEntrypoint,
        customEnv = customEnv,
        secretEnvKeys = secretEnvKeys,
        workingDir = workingDir,
        user = user,
        memoryLimitMb = memoryLimitMb,
        powerProfile = powerProfile,
        restartPolicy = restartPolicy,
        podId = podId,
        serviceName = serviceName,
        healthcheck = healthcheck,
    )
    override fun updateOciContainerConfig(updated: OciContainerConfig) = ociVault.updateOciContainerConfig(updated)
    override fun setOciContainerManuallyStopped(id: Int, stopped: Boolean) =
        ociVault.setOciContainerManuallyStopped(id, stopped)
    override fun deleteOciContainerFiles(id: Int) = ociVault.deleteOciContainerFiles(id)
    override fun listOciPods(): List<OciPodRecord> = ociVault.listOciPods()
    override fun saveOrReplaceOciPod(record: OciPodRecord) = ociVault.saveOrReplaceOciPod(record)
    override fun deleteOciPod(podId: String) = ociVault.deleteOciPod(podId)
    override fun removeMemberFromOciPods(memberId: Int) = ociVault.removeMemberFromOciPods(memberId)
    override fun beginRecreateOciRootfs(id: Int, sizeGb: Int): Pair<File, File?> =
        ociVault.beginRecreateOciRootfs(id, sizeGb)
    override fun commitRecreateOciRootfs(bakFile: File?) = ociVault.commitRecreateOciRootfs(bakFile)
    override fun rollbackRecreateOciRootfs(id: Int, bakFile: File?) = ociVault.rollbackRecreateOciRootfs(id, bakFile)
    override fun listOciMirrors(): List<String> = ociVault.listOciMirrors()
    override fun saveOciMirrors(rawMirrors: List<String>) = ociVault.saveOciMirrors(rawMirrors)

    // Verified distro downloads & SAF tarball cache
    override fun downloadAndVerifyDistro(
        distroId: String,
        mirrorId: String,
        onProgress: (ProgressEvent) -> Unit,
    ): Pair<DistroSpec, File> =
        distroDownloader.downloadAndVerifyDistro(distroId, mirrorId, onProgress)
    override fun copySafTarballToCache(input: InputStream, nameHint: String): File =
        distroDownloader.copySafTarballToCache(input, nameHint)
}
