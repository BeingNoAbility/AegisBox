package io.github.beingnoability.aegisbox.core

import io.github.beingnoability.aegisbox.R
import io.github.beingnoability.aegisbox.ui.DesktopInstallController
import io.github.beingnoability.aegisbox.ui.DesktopInstallOutcome
import io.github.beingnoability.aegisbox.ui.InstanceSshController
import io.github.beingnoability.aegisbox.ui.SshBusyStage
import io.github.beingnoability.aegisbox.ui.UiText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class DistroSshSystemTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    private fun readSshBytes(buf: ByteBuffer): ByteArray {
        val len = buf.int
        assertTrue("SSH wire length must be non-negative, got $len", len >= 0 && len <= buf.remaining())
        return ByteArray(len).also { buf.get(it) }
    }

    private fun buildSyntheticPubKey(keyType: String, payloadSize: Int = 32, comment: String = ""): String {
        val out = ByteArrayOutputStream()
        val typeBytes = keyType.toByteArray(Charsets.US_ASCII)
        out.write(ByteBuffer.allocate(4).putInt(typeBytes.size).array())
        out.write(typeBytes)
        out.write(ByteBuffer.allocate(4).putInt(payloadSize).array())
        out.write(ByteArray(payloadSize) { (it + 7).toByte() })
        val b64 = Base64.getEncoder().encodeToString(out.toByteArray())
        return if (comment.isEmpty()) "$keyType $b64" else "$keyType $b64 $comment"
    }

    /* ==================== 1. ECDSA P-256 Keygen & OpenSSH PEM Round-Trip ==================== */

    @Test
    fun generateEcdsaP256KeyPair_producesValidRfc5656AndOpenSshV1Across20Keys() {
        val decoder = Base64.getDecoder()
        repeat(20) { idx ->
            val comment = if (idx % 2 == 0) "aegisbox" else "user_$idx@phone.local"
            val kp = SshKeyTools.generateEcdsaP256KeyPair(comment)

            val validated = SshKeyTools.validateAndNormalizePublicKey(kp.publicKeyLine)
            assertTrue("Generated key #$idx must pass validator", validated is SshKeyValidationResult.Valid)
            val valid = validated as SshKeyValidationResult.Valid
            assertEquals("ecdsa-sha2-nistp256", valid.keyType)
            assertEquals(comment, valid.comment)
            assertEquals(kp.fingerprintSha256, valid.fingerprintSha256)
            assertTrue(kp.fingerprintSha256.startsWith("SHA256:"))
            assertFalse(kp.fingerprintSha256.endsWith("="))

            // Verify RFC 5656 public blob layout: keyType + curve + 65-byte uncompressed Q (0x04 || X32 || Y32)
            val pubBlob = decoder.decode(kp.publicKeyLine.split(' ')[1])
            val pubBuf = ByteBuffer.wrap(pubBlob)
            assertEquals("ecdsa-sha2-nistp256", String(readSshBytes(pubBuf), Charsets.US_ASCII))
            assertEquals("nistp256", String(readSshBytes(pubBuf), Charsets.US_ASCII))
            val qBytes = readSshBytes(pubBuf)
            assertEquals("Uncompressed P-256 point Q must be strictly 65 bytes", 65, qBytes.size)
            assertEquals("Uncompressed point marker must be 0x04", 0x04.toByte(), qBytes[0])
            assertEquals(0, pubBuf.remaining())

            // Verify OpenSSH openssh-key-v1 PEM framing & inner binary layout
            assertTrue(kp.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
            assertTrue(kp.privateKeyPem.endsWith("\n-----END OPENSSH PRIVATE KEY-----\n"))
            val bodyLines = kp.privateKeyPem.lines().drop(1).dropLast(2)
            assertTrue(bodyLines.isNotEmpty())
            assertTrue("PEM lines must wrap at <= 70 chars", bodyLines.all { it.length in 1..70 })

            val outer = decoder.decode(bodyLines.joinToString(""))
            val magic = "openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII)
            assertArrayEquals(magic, outer.copyOfRange(0, magic.size))
            val outerBuf = ByteBuffer.wrap(outer, magic.size, outer.size - magic.size)
            assertEquals("none", String(readSshBytes(outerBuf), Charsets.US_ASCII))
            assertEquals("none", String(readSshBytes(outerBuf), Charsets.US_ASCII))
            assertEquals(0, readSshBytes(outerBuf).size)
            assertEquals(1, outerBuf.int)
            val embeddedPub = readSshBytes(outerBuf)
            assertArrayEquals(pubBlob, embeddedPub)

            val privSec = readSshBytes(outerBuf)
            assertEquals(0, outerBuf.remaining())
            assertEquals("Private section must be padded to blocksize 8", 0, privSec.size % 8)

            val privBuf = ByteBuffer.wrap(privSec)
            val check1 = privBuf.int
            val check2 = privBuf.int
            assertEquals("checkint values must match", check1, check2)
            assertEquals("ecdsa-sha2-nistp256", String(readSshBytes(privBuf), Charsets.US_ASCII))
            assertEquals("nistp256", String(readSshBytes(privBuf), Charsets.US_ASCII))
            assertArrayEquals(qBytes, readSshBytes(privBuf))
            val privScalarBytes = readSshBytes(privBuf)
            assertTrue("Private scalar mpint must be positive", BigInteger(privScalarBytes).signum() > 0)
            assertEquals(comment, String(readSshBytes(privBuf), Charsets.US_ASCII))

            // Remaining bytes must be strictly 1, 2, ..., k
            var expectedPad = 1
            while (privBuf.hasRemaining()) {
                assertEquals(expectedPad.toByte(), privBuf.get())
                expectedPad++
            }
        }
    }

    @Test
    fun fixedUnsigned32_handlesLeadingZerosAndSignByteBoundary() {
        val one = SshKeyTools.fixedUnsigned32(BigInteger.ONE)
        assertEquals(32, one.size)
        assertEquals(0.toByte(), one[0])
        assertEquals(1.toByte(), one[31])

        // 31-byte coordinate (leading zero byte required)
        val short31 = BigInteger(1, ByteArray(31) { 0xAB.toByte() })
        val padded = SshKeyTools.fixedUnsigned32(short31)
        assertEquals(32, padded.size)
        assertEquals(0.toByte(), padded[0])
        assertEquals(0xAB.toByte(), padded[1])

        // 32-byte coordinate with MSB=1 (BigInteger.toByteArray() has 33 bytes starting with 0x00)
        val highMsb = BigInteger(1, ByteArray(32) { 0xFF.toByte() })
        assertEquals(33, highMsb.toByteArray().size)
        val stripped = SshKeyTools.fixedUnsigned32(highMsb)
        assertEquals(32, stripped.size)
        assertEquals(0xFF.toByte(), stripped[0])
        assertEquals(0xFF.toByte(), stripped[31])
    }

    /* ==================== 2. Anti-Injection Public Key Validator ==================== */

    @Test
    fun validateAndNormalizePublicKey_acceptsAllowlistedTypesAndRejectsInjections() {
        val validEd = buildSyntheticPubKey("ssh-ed25519", 32, "dev@workstation")
        val validRsa = buildSyntheticPubKey("ssh-rsa", 64)
        val validP384 = buildSyntheticPubKey("ecdsa-sha2-nistp384", 97, "laptop-1")
        val validP521 = buildSyntheticPubKey("ecdsa-sha2-nistp521", 133, "u+1:a")

        val resEd = SshKeyTools.validateAndNormalizePublicKey("  \t$validEd \t ")
        assertTrue(resEd is SshKeyValidationResult.Valid)
        assertEquals(validEd, (resEd as SshKeyValidationResult.Valid).normalized)

        assertTrue(SshKeyTools.validateAndNormalizePublicKey(validRsa) is SshKeyValidationResult.Valid)
        assertTrue(SshKeyTools.validateAndNormalizePublicKey(validP384) is SshKeyValidationResult.Valid)
        assertTrue(SshKeyTools.validateAndNormalizePublicKey(validP521) is SshKeyValidationResult.Valid)

        // Mismatched wire key-type inside Base64
        val forgedBlob = validRsa.split(' ')[1]
        val forgedMismatch = "ssh-ed25519 $forgedBlob evil@host"

        val rejected = listOf(
            "",
            "   ",
            "$validEd\n",
            "$validEd\r",
            "$validEd\r\n$validRsa",
            "$validEd\u0000",
            "$validEd\u007F",
            "command=\"id\" $validEd",
            "no-pty,permitopen=\"127.0.0.1:22\" $validEd",
            "environment=\"LD_PRELOAD=/tmp/x\" $validEd",
            forgedMismatch,
            buildSyntheticPubKey("ssh-dss", 32, "legacy"),
            "${buildSyntheticPubKey("ssh-ed25519", 32)} bad;comment",
            "${buildSyntheticPubKey("ssh-ed25519", 32)} \$(whoami)",
            "${buildSyntheticPubKey("ssh-ed25519", 32)} `id`",
            "${buildSyntheticPubKey("ssh-ed25519", 32)} \"quoted\"",
            "${buildSyntheticPubKey("ssh-ed25519", 32)} two words",
            "${buildSyntheticPubKey("ssh-ed25519", 32)} ${"a".repeat(65)}",
            "ssh-ed25519 ${"A".repeat(4100)}",
        )
        for (bad in rejected) {
            assertEquals("Expected Invalid for: $bad", SshKeyValidationResult.Invalid, SshKeyTools.validateAndNormalizePublicKey(bad))
        }

        // Deduplication by fingerprint & max 8 cap
        val dupWithDifferentComment = "${validEd.substringBeforeLast(' ')} other@laptop"
        val tenKeys = listOf(validEd, dupWithDifferentComment) + (1..10).map {
            SshKeyTools.generateEcdsaP256KeyPair("k$it").publicKeyLine
        }
        val sanitized = SshKeyTools.sanitizeAuthorizedKeys(tenKeys)
        assertEquals(SshKeyTools.MAX_AUTHORIZED_KEYS, sanitized.size)
        assertEquals(validEd, sanitized.first())
    }

    /* ==================== 3. DistroSshProfiles Script Generation ==================== */

    @Test
    fun distroSshProfiles_generatesSafeInstallSyncStartProbeAndStopScripts() {
        val alpine = DistroSshProfiles.buildInstallScript(DistroMirrorCatalog.DISTRO_ALPINE)
        assertTrue(alpine.contains("apk add --no-cache dropbear dropbear-scp openssh-sftp-server"))

        val debian = DistroSshProfiles.buildInstallScript(DistroMirrorCatalog.DISTRO_DEBIAN_13)
        assertTrue(debian.contains("DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends dropbear-bin openssh-sftp-server"))
        assertFalse("Must NEVER install Debian dropbear metapackage", Regex("apt-get install[^\\n]*\\sdropbear(\\s|\$)").containsMatchIn(debian))

        val arch = DistroSshProfiles.buildInstallScript(DistroMirrorCatalog.DISTRO_ARCH)
        assertTrue(arch.contains("pacman -Sy --noconfirm --needed dropbear && (pacman -S --noconfirm --needed openssh || true)"))
        assertFalse("Must not enable systemd sshd on Arch", arch.contains("systemctl"))
        assertFalse("Must not launch sshd on Arch", arch.contains("sshd"))

        // SFTP self-healing symlink, /usr/bin/sudo non-login PATH link & unsupported PM fallback
        assertTrue(debian.contains("/usr/lib/openssh/sftp-server"))
        assertTrue(debian.contains("/usr/lib/ssh/sftp-server"))
        assertTrue(debian.contains("/usr/libexec/sftp-server"))
        assertTrue(debian.contains("ln -s /run/aegis/bin/aegis-sudo /usr/bin/sudo"))
        assertTrue(debian.contains(DistroSshProfiles.MARKER_UNSUPPORTED_PM))
        assertTrue(debian.contains("exit ${DistroSshProfiles.EXIT_UNSUPPORTED_PM}"))

        // Refuses empty/invalid keys on start
        assertNull(DistroSshProfiles.buildStartDropbearScript(1, 0, false, emptyList()))
        assertNull(DistroSshProfiles.buildStartDropbearScript(1, 0, false, listOf("command=\"id\" ssh-ed25519 AAAA")))

        val key = SshKeyTools.generateEcdsaP256KeyPair("tester").publicKeyLine
        val sync = DistroSshProfiles.buildSyncAuthorizedKeysScript(listOf(key, "bad\nkey"))
        assertTrue(sync.contains("chmod go-w \"\$HOME_DIR\""))
        assertTrue(sync.contains("<<'AEGIS_EOF'"))
        assertTrue(sync.contains("mktemp"))
        assertTrue(sync.contains("chmod 600"))
        assertTrue(sync.contains("mv -f"))
        assertTrue(sync.contains(DistroSshProfiles.MANAGED_KEYS_BEGIN))
        assertTrue(sync.contains(DistroSshProfiles.MANAGED_KEYS_END))
        assertTrue(sync.contains(key))
        assertFalse(sync.contains("bad\nkey"))

        val startLocal = DistroSshProfiles.buildStartDropbearScript(2, 0, false, listOf(key))
        assertNotNull(startLocal)
        assertTrue(startLocal!!.contains("unset AEGIS_AUDIO_TOKEN AEGIS_SUDO_TOKEN"))
        assertTrue(startLocal.contains("chmod go-w /home/aegis"))
        assertTrue(startLocal.contains("-w -s -e -K 30"))
        assertTrue(startLocal.contains("</dev/null"))
        assertTrue(startLocal.contains("BIND='127.0.0.1'"))
        assertTrue(startLocal.contains("PORT='2202'"))
        assertTrue(startLocal.contains("dropbear_ed25519_host_key"))

        val startLan = DistroSshProfiles.buildStartDropbearScript(2, 2299, true, listOf(key))!!
        assertTrue(startLan.contains("BIND='0.0.0.0'"))
        assertTrue(startLan.contains("PORT='2299'"))

        val startPrivateNetNs = DistroSshProfiles.buildStartDropbearScript(2, 2299, true, listOf(key), inPrivateNetNs = true)!!
        assertTrue("inPrivateNetNs=true must force Dropbear bind to 127.0.0.1 even when bindLan=true", startPrivateNetNs.contains("BIND='127.0.0.1'"))
        assertTrue(startPrivateNetNs.contains("PORT='2299'"))

        val parsed = DistroSshProfiles.parseProbeOutput("installed=1\nrunning=1\npid=4321\npm=apt\n")
        assertTrue(parsed.installed)
        assertTrue(parsed.running)
        assertEquals(4321, parsed.pid)
        assertEquals("apt", parsed.packageManager)

        val stop = DistroSshProfiles.buildStopScript()
        assertTrue(stop.contains("/proc/\$oldpid/comm"))
        assertTrue(stop.contains("kill -TERM"))

        assertEquals("adb forward tcp:2201 tcp:2201 && ssh -p 2201 aegis@127.0.0.1", DistroSshProfiles.usbForwardCommand(2201))
        assertEquals("ssh -p 2201 aegis@127.0.0.1", DistroSshProfiles.localCommand(2201))
        assertEquals("ssh -p 2201 aegis@<PHONE_IP>", DistroSshProfiles.lanCommand(2201))
    }

    /* ==================== 4. Vault Persistence & Controller Lifecycle ==================== */

    @Test
    fun instanceVault_persistsSshSanitizesPortAndKeysAndResetsOnRestore() {
        val vault = VaultManager(tmpDir.newFolder("files"), tmpDir.newFolder("cache"))
        val cfg = vault.allocateSparseInstance("dev", "Ubuntu 24.04.5 LTS", 8, sshEnabled = true)
        assertTrue(cfg.ssh.enabled)
        assertEquals(0, cfg.ssh.port)
        assertFalse(cfg.ssh.bindLan)
        assertTrue(cfg.ssh.authorizedKeys.isEmpty())

        val keys = (1..10).map { SshKeyTools.generateEcdsaP256KeyPair("k$it").publicKeyLine } + "invalid\nkey"
        val updated = vault.updateInstanceSsh(
            cfg.id,
            InstanceSshConfig(enabled = true, port = 2244, bindLan = true, authorizedKeys = keys),
        )
        assertNotNull(updated)
        assertEquals(2244, updated!!.ssh.port)
        assertTrue(updated.ssh.bindLan)
        assertEquals(SshKeyTools.MAX_AUTHORIZED_KEYS, updated.ssh.authorizedKeys.size)

        // Reload from disk and verify out-of-range port coerces to 0
        val reloaded = vault.listConfigs().first { it.id == cfg.id }
        assertEquals(updated.ssh, reloaded.ssh)

        val badPort = vault.updateInstanceSsh(cfg.id, updated.ssh.copy(port = 22))
        assertEquals(0, badPort!!.ssh.port)
        assertNull(vault.updateInstanceSsh(999, InstanceSshConfig()))

        // .abox restore MUST reset SSH to disabled + empty keys + port 0
        val (slotId, _) = vault.prepareRestoreSlot()
        val restored = vault.commitRestoredSlot(slotId, BackupManifestDto(name = "bak", distro = "Debian 13", sizeGb = 8))
        assertEquals(InstanceSshConfig(), restored.ssh)
    }

    @Test
    fun controller_enforcesPortCollisionsAndNeverInstallsOnAutoStart() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vault = VaultManager(tmpDir.newFolder("f2"), tmpDir.newFolder("c2"))
        val key = SshKeyTools.generateEcdsaP256KeyPair("auto").publicKeyLine
        val inst1 = vault.allocateSparseInstance("h1", "Alpine 3.21", 4, distroId = DistroMirrorCatalog.DISTRO_ALPINE)
        val inst2 = vault.allocateSparseInstance("h2", "Ubuntu 24.04", 8, distroId = DistroMirrorCatalog.DISTRO_UBUNTU)
        vault.updateInstanceSsh(inst1.id, InstanceSshConfig(enabled = true, port = 2250, authorizedKeys = listOf(key)))

        val ociImg = OciImageRecord("img1", "nginx:alpine", "arm64", "sha256:a", emptyList(), emptyList(), emptyList(), emptyList(), "/", "", listOf(80), 100L)
        vault.allocateOciContainer("web", ociImg, 2, "isolated_net_ns", listOf(OciPortConfig(8080, 80)), emptyList())

        val execLog = mutableListOf<Pair<Boolean, String>>()
        val fakeDaemon = FakeSshDaemonGateway { laneB, script ->
            execLog.add(laneB to script)
            when {
                script.contains("installed=\$installed") -> DaemonExecResult(0, "installed=0\nrunning=0\npid=\npm=apk\n", "")
                else -> DaemonExecResult(0, "", "")
            }
        }
        val banners = mutableListOf<UiText>()
        val controller = InstanceSshController(
            scope = this,
            daemon = fakeDaemon,
            vault = vault,
            activeMaintenanceIds = mutableSetOf(),
            onStatusBanner = { banners.add(it) },
            ioDispatcher = dispatcher,
        )

        // Port collision against both inst1 (2250) and OCI container (8080)
        val usedFor2 = controller.usedPortsExcluding(inst2.id)
        assertTrue(2250 in usedFor2)
        assertTrue(8080 in usedFor2)
        assertTrue(controller.hasPortCollision(inst2.id, 2250))
        assertTrue(controller.hasPortCollision(inst2.id, 8080))
        assertFalse(controller.hasPortCollision(inst2.id, 2251))

        // autoStartSshIfReady MUST NOT install Dropbear when probe reports installed=0
        val fresh1 = vault.listConfigs().first { it.id == inst1.id }
        val started = controller.autoStartSshIfReadySuspend(fresh1)
        advanceUntilIdle()
        assertFalse(started)
        assertTrue("autoStart must NEVER invoke Lane B install", execLog.none { it.first })
        assertEquals(false, controller.sshStates.value[inst1.id]?.installed)

        // saveAndApplySsh while running installs via Lane B, syncs keys & starts in Lane A
        var installedNow = false
        val fakeDaemonInstall = FakeSshDaemonGateway { laneB, script ->
            execLog.add(laneB to script)
            when {
                script.contains("installed=\$installed") ->
                    DaemonExecResult(0, "installed=${if (installedNow) 1 else 0}\nrunning=0\npid=\npm=apk\n", "")
                laneB && script.contains(DistroSshProfiles.MARKER_INSTALLED) -> {
                    installedNow = true
                    DaemonExecResult(0, "${DistroSshProfiles.MARKER_INSTALLED}\n", "")
                }
                script.contains(DistroSshProfiles.MARKER_KEYS_SYNCED) ->
                    DaemonExecResult(0, "${DistroSshProfiles.MARKER_KEYS_SYNCED}\n", "")
                script.contains(DistroSshProfiles.MARKER_STARTED) ->
                    DaemonExecResult(0, "${DistroSshProfiles.MARKER_STARTED} pid=9001 bind=127.0.0.1 port=2255\n", "")
                else -> DaemonExecResult(0, "", "")
            }
        }
        val maintenanceIds = mutableSetOf<Int>()
        val ctl2 = InstanceSshController(
            scope = this,
            daemon = fakeDaemonInstall,
            vault = vault,
            activeMaintenanceIds = maintenanceIds,
            ioDispatcher = dispatcher,
        )
        // Mutual exclusion: busy maintenance blocks saveAndApplySsh cleanly
        maintenanceIds.add(inst2.id)
        ctl2.saveAndApplySsh(inst2, InstanceSshConfig(enabled = true, port = 2255, authorizedKeys = listOf(key)), isRunning = true, isFrozen = false)
        advanceUntilIdle()
        assertFalse(ctl2.sshStates.value[inst2.id]?.running == true)
        maintenanceIds.remove(inst2.id)

        // Once maintenance clears, saveAndApplySsh installs & starts Dropbear cleanly
        ctl2.saveAndApplySsh(inst2, InstanceSshConfig(enabled = true, port = 2255, authorizedKeys = listOf(key)), isRunning = true, isFrozen = false)
        advanceUntilIdle()
        val live2 = ctl2.sshStates.value[inst2.id]
        assertNotNull(live2)
        assertEquals(true, live2!!.installed)
        assertEquals(true, live2.running)
        assertEquals(2255, live2.activePort)
        assertTrue("Maintenance lock must be released after install", inst2.id !in maintenanceIds)
    }

    @Test
    fun p1_1_atomicMaintenanceExclusion_refusesConcurrentInstallAndPreservesOwnerLock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vault = VaultManager(tmpDir.newFolder("f3"), tmpDir.newFolder("c3"))
        val key = SshKeyTools.generateEcdsaP256KeyPair("race").publicKeyLine
        val inst = vault.allocateSparseInstance("dev", "Alpine 3.21", 4, distroId = DistroMirrorCatalog.DISTRO_ALPINE)

        // Case A: pre-held maintenance lock blocks immediately without stealing lock or executing anything
        val preHeldExecs = mutableListOf<Pair<Boolean, String>>()
        val preHeldBanners = mutableListOf<UiText>()
        val preHeldMaint = mutableSetOf(inst.id)
        val preHeldCtl = InstanceSshController(
            scope = this,
            daemon = FakeSshDaemonGateway { laneB, script -> preHeldExecs.add(laneB to script); DaemonExecResult(0, "", "") },
            vault = vault,
            activeMaintenanceIds = preHeldMaint,
            onStatusBanner = { preHeldBanners.add(it) },
            ioDispatcher = dispatcher,
        )
        preHeldCtl.saveAndApplySsh(inst, InstanceSshConfig(enabled = true, port = 2260, authorizedKeys = listOf(key)), isRunning = true, isFrozen = false)
        advanceUntilIdle()
        assertTrue("Pre-held maintenance lock must prevent any execCommand", preHeldExecs.isEmpty())
        assertTrue("Pre-held maintenance lock must emit ssh_busy_maintenance", preHeldBanners.any { (it as? UiText.Res)?.resId == R.string.ssh_busy_maintenance })
        assertTrue("Pre-held maintenance lock must remain owned by desktop", inst.id in preHeldMaint)

        // Case B: desktop claims activeMaintenanceIds right during SSH's probe window (TOCTOU race)
        val maintenanceIds = mutableSetOf<Int>()
        val execCommands = mutableListOf<Pair<Boolean, String>>()
        val banners = mutableListOf<UiText>()
        val raceDaemon = FakeSshDaemonGateway { laneB, script ->
            execCommands.add(laneB to script)
            if (script.contains("installed=\$installed")) {
                maintenanceIds.add(inst.id) // Simulate concurrent DesktopInstallController claim mid-probe
                DaemonExecResult(0, "installed=0\nrunning=0\npid=\npm=apk\n", "")
            } else {
                DaemonExecResult(0, "", "")
            }
        }
        val sshCtl = InstanceSshController(
            scope = this,
            daemon = raceDaemon,
            vault = vault,
            activeMaintenanceIds = maintenanceIds,
            onStatusBanner = { banners.add(it) },
            ioDispatcher = dispatcher,
        )
        sshCtl.saveAndApplySsh(inst, InstanceSshConfig(enabled = true, port = 2260, authorizedKeys = listOf(key)), isRunning = true, isFrozen = false)
        advanceUntilIdle()

        assertTrue("SSH must NEVER invoke Lane B install when maintenance lock is held", execCommands.none { it.first || it.second.contains(DistroSshProfiles.MARKER_INSTALLED) })
        assertTrue("SSH must emit ssh_busy_maintenance banner", banners.any { (it as? UiText.Res)?.resId == R.string.ssh_busy_maintenance })
        assertTrue("SSH must NOT remove Desktop's maintenance lock", inst.id in maintenanceIds)
        val sshState = sshCtl.sshStates.value[inst.id]
        assertEquals(false, sshState?.busy)
        assertEquals(SshBusyStage.IDLE, sshState?.stage)
        assertNull(sshState?.lastError)

        // Case C (reverse direction): DesktopInstallController returns Busy and NEVER steals SSH's maintenance lock
        val desktopCtl = DesktopInstallController(
            daemon = raceDaemon,
            vault = vault,
            activeMaintenanceIds = maintenanceIds,
            hostStorageProvider = { HostStorageSnapshot() },
            updateDesktop = {},
            onConfigsMutated = {},
            onRefreshTelemetry = {},
        )
        assertEquals(DesktopInstallOutcome.Busy, desktopCtl.installProfileSuspend(inst.id, DesktopProfiles.ID_XFCE))
        assertFalse(desktopCtl.isInstalling(inst.id))
        assertTrue("DesktopInstallController must NOT remove existing maintenance lock", inst.id in maintenanceIds)
    }

    @Test
    fun p1_2_p2_2_collectUsedTcpPortsExcluding_detectsLinuxAndTcpOciOnly() {
        val linux = listOf(
            InstanceConfig(id = 1, name = "self", distro = "Alpine", sizeGb = 4, ssh = InstanceSshConfig(enabled = true, port = 2201)),
            InstanceConfig(id = 2, name = "def", distro = "Alpine", sizeGb = 4, ssh = InstanceSshConfig(enabled = true, port = 0)),
            InstanceConfig(id = 3, name = "custom", distro = "Ubuntu", sizeGb = 8, ssh = InstanceSshConfig(enabled = false, port = 2266)),
            InstanceConfig(id = 4, name = "off", distro = "Debian", sizeGb = 8, ssh = InstanceSshConfig(enabled = false, port = 0)),
        )
        val oci = listOf(
            OciContainerConfig(
                id = 100,
                name = "web-dns",
                imageRef = "nginx:alpine",
                sizeGb = 2,
                ociUidBase = 200_008_000,
                ports = listOf(
                    OciPortConfig(hostPort = 8080, containerPort = 80, protocol = "tcp"),
                    OciPortConfig(hostPort = 5353, containerPort = 53, protocol = "udp"),
                    OciPortConfig(hostPort = 51820, containerPort = 51820, protocol = "UDP"),
                ),
            ),
        )

        val used = SshKeyTools.collectUsedTcpPortsExcluding(1, linux, oci)
        assertEquals(setOf(2202, 2266, 8080), used)
        assertEquals(used, InstanceSshController.collectUsedPortsExcluding(1, linux, oci))
        assertFalse("Own port must be excluded", 2201 in used)
        assertFalse("Disabled host with default port must not reserve port", 2204 in used)
        assertFalse("UDP-only OCI hostPort must NOT cause TCP SSH collision", 5353 in used)
        assertFalse("Uppercase UDP OCI hostPort must NOT cause TCP SSH collision", 51820 in used)
    }

    @Test
    fun stoppedHost_emitsNoKeysErrorWhenEnabledWithoutKeysAndPersistsDisableWithZeroKeys() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vault = VaultManager(tmpDir.newFolder("f4"), tmpDir.newFolder("c4"))
        val key = SshKeyTools.generateEcdsaP256KeyPair("stopped").publicKeyLine
        val inst = vault.allocateSparseInstance("h-stop", "Ubuntu 24.04", 8, distroId = DistroMirrorCatalog.DISTRO_UBUNTU)
        val banners = mutableListOf<UiText>()
        val controller = InstanceSshController(
            scope = this,
            daemon = FakeSshDaemonGateway { _, _ -> DaemonExecResult(0, "", "") },
            vault = vault,
            activeMaintenanceIds = mutableSetOf(),
            onStatusBanner = { banners.add(it) },
            ioDispatcher = dispatcher,
        )

        // Enabling SSH on a stopped host with 0 keys surfaces ERR_CODE_NO_KEYS and does not increment savedSeq
        controller.saveAndApplySsh(inst, InstanceSshConfig(enabled = true, port = 2201, authorizedKeys = emptyList()), isRunning = false, isFrozen = false)
        advanceUntilIdle()
        val s1 = controller.sshStates.value[inst.id]!!
        assertEquals(InstanceSshController.ERR_CODE_NO_KEYS, s1.lastError)
        assertEquals(0L, s1.savedSeq)
        assertEquals(R.string.ssh_err_no_keys, (banners.last() as UiText.Res).resId)

        // Adding a key & saving clears ERR_CODE_NO_KEYS and increments savedSeq
        controller.saveAndApplySsh(inst, InstanceSshConfig(enabled = true, port = 2201, authorizedKeys = listOf(key)), isRunning = false, isFrozen = false)
        advanceUntilIdle()
        val s2 = controller.sshStates.value[inst.id]!!
        assertNull(s2.lastError)
        assertEquals(1L, s2.savedSeq)
        assertEquals(listOf(key), vault.listConfigs().first { it.id == inst.id }.ssh.authorizedKeys)

        // Removing last key + disabling SSH clears lastError, increments savedSeq, and persists empty authorizedKeys
        controller.saveAndApplySsh(inst, InstanceSshConfig(enabled = false, port = 2202, authorizedKeys = emptyList()), isRunning = false, isFrozen = false)
        advanceUntilIdle()
        val s3 = controller.sshStates.value[inst.id]!!
        assertNull(s3.lastError)
        assertEquals(2L, s3.savedSeq)
        val persisted = vault.listConfigs().first { it.id == inst.id }.ssh
        assertFalse(persisted.enabled)
        assertEquals(2202, persisted.port)
        assertTrue(persisted.authorizedKeys.isEmpty())
    }

    private class FakeSshDaemonGateway(
        private val onExec: (laneB: Boolean, script: String) -> DaemonExecResult,
    ) : DaemonGateway {
        override val isConnected: Boolean = true
        override fun clearStatusListener(expected: ((Boolean, String) -> Unit)?) {}
        override fun startServerAndConnect(dnsPort: Int, onStatusChanged: ((Boolean, String) -> Unit)?) {}
        override fun probeRawJson(): String = "{}"
        override fun listInstances(): List<LiveInstanceStatus> = emptyList()
        override fun updateNetRelay(sockPath: String?, token: String?) {}
        override fun createPod(podId: String, name: String, dnsPort: Int, proxyUrl: String?, netRelaySockPath: String?, netRelayToken: String?) =
            LivePodStatus(podId, name, 1, emptyList(), emptyList(), false)
        override fun stopPod(podId: String) {}
        override fun listPods(): List<LivePodStatus> = emptyList()
        override fun formatExt4(imagePath: String, label: String, reservedBlocksPct: Int) {}
        override fun resizeInstanceRootfs(id: Int, imagePath: String, newSizeGb: Int) = StorageOpResultDto()
        override fun resizeOciVolume(volumeName: String, volumeImagePath: String, newSizeGb: Int) = StorageOpResultDto()
        override fun trimInstanceOffline(id: Int, imagePath: String) = StorageOpResultDto()
        override fun trimOciVolume(volumeName: String, volumeImagePath: String) = StorageOpResultDto()
        override fun extractRootfs(imagePath: String, tarPath: String, instId: Int, username: String) {}
        override fun applyOciLayers(imagePath: String, layers: List<Pair<String, String>>, instId: Int, ociUidBase: Int) {}
        override fun formatVolume(volumeName: String, volumeImagePath: String) {}
        override fun startOciContainer(cfg: OciContainerConfig, dnsPort: Int, proxyUrl: String?, vaultMgr: VaultStore, resolvedEnv: List<String>, netRelaySockPath: String?, netRelayToken: String?, timezone: String?, tzPosix: String?) {}
        override fun startInstance(cfg: InstanceConfig, dnsPort: Int, audioToken: String?, driverOverlayDir: String?, sudoToken: String?, proxyUrl: String?, ociCtlToken: String?, timezone: String?, tzPosix: String?, netRelaySockPath: String?, netRelayToken: String?, publishedPorts: List<OciPortConfig>) {}
        override fun updateProxyUrl(id: Int, proxyUrl: String?) {}
        override fun updateInstanceLocale(id: Int, locale: String?): Boolean = true
        override fun setPowerProfile(id: Int, profile: String) {}
        override fun exportBackupToStream(cfg: InstanceConfig, output: OutputStream, onBytes: (Long) -> Unit) = BackupManifestDto()
        override fun importBackupFromStream(imagePath: String, input: InputStream, onBytes: (Long) -> Unit) = BackupManifestDto()
        override fun createCheckpoint(deltaPath: String, label: String) {}
        override fun commitCheckpoint(id: Int, imagePath: String, deltaPath: String) {}
        override fun copyExchangeFile(id: Int, hostSrcPath: String, guestFilename: String) = ""
        override fun listExchangeFiles(id: Int): List<ExchangeFileEntry> = emptyList()
        override fun exportExchangeFileToStream(id: Int, guestFilename: String, out: OutputStream, onProgress: (Long) -> Unit) = ExchangeExportResult()
        override fun launchPresenter(id: Int, displaySockPath: String, width: Int, height: Int, token: String, testPattern: Boolean, refreshHz: Int, dpi: Int) = ""
        override fun stopPresenter(id: Int) {}
        override fun stopInstance(id: Int) {}
        override fun freezeInstance(id: Int) {}
        override fun thawInstance(id: Int) {}
        override fun trimInstance(id: Int) = StorageOpResultDto()
        override fun execCommand(id: Int, laneB: Boolean, argv: List<String>, cwd: String): DaemonExecResult =
            onExec(laneB, argv.lastOrNull().orEmpty())
        override fun openExecStream(id: Int, laneB: Boolean, argv: List<String>, cwd: String, exclusive: Boolean, onLine: (String, Boolean) -> Unit, onExit: (Int) -> Unit): ExecStreamHandle =
            throw UnsupportedOperationException()
        override fun refreshXlorieXkb(id: Int): Boolean = false
        override fun openPty(id: Int, cols: Int, rows: Int, onOutputBytes: (ByteArray) -> Unit, onExit: (Int) -> Unit): PtyHandle =
            throw UnsupportedOperationException()
        override fun shutdownDaemon() {}
        override fun closeLocalServer() {}
    }
}
