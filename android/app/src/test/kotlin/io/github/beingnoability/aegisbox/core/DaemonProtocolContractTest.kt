package io.github.beingnoability.aegisbox.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden wire-format contract tests guaranteeing every Kotlin RPC request and response matches
 * `runtime/aegis-proto/src/lib.rs` exact tag names, field names, and serde enum spellings!
 */
class DaemonProtocolContractTest {

    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun serializesSimpleControlOpsWithExactSnakeCaseTags() {
        assertEquals("auth", parse(DaemonWireBuilder.auth("tok64"))["op"]?.jsonPrimitive?.content)
        assertEquals("tok64", parse(DaemonWireBuilder.auth("tok64"))["token"]?.jsonPrimitive?.content)
        assertEquals("ping", parse(DaemonWireBuilder.ping())["op"]?.jsonPrimitive?.content)
        assertEquals("probe", parse(DaemonWireBuilder.probe())["op"]?.jsonPrimitive?.content)
        assertEquals("list_instances", parse(DaemonWireBuilder.listInstances())["op"]?.jsonPrimitive?.content)
        assertEquals("list_pods", parse(DaemonWireBuilder.listPods())["op"]?.jsonPrimitive?.content)
        assertEquals("shutdown_daemon", parse(DaemonWireBuilder.shutdownDaemon())["op"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesInstanceLifecycleAndDnsOpsMatchingAegisProto() {
        val dns = parse(DaemonWireBuilder.updateDnsPort(5353))
        assertEquals("update_dns_port", dns["op"]?.jsonPrimitive?.content)
        assertEquals(5353, dns["port"]?.jsonPrimitive?.int)

        assertEquals("stop_instance", parse(DaemonWireBuilder.stopInstance(7))["op"]?.jsonPrimitive?.content)
        assertEquals(7, parse(DaemonWireBuilder.stopInstance(7))["id"]?.jsonPrimitive?.int)
        assertEquals("freeze_instance", parse(DaemonWireBuilder.freezeInstance(7))["op"]?.jsonPrimitive?.content)
        assertEquals("thaw_instance", parse(DaemonWireBuilder.thawInstance(7))["op"]?.jsonPrimitive?.content)
        assertEquals("trim_instance", parse(DaemonWireBuilder.trimInstance(7))["op"]?.jsonPrimitive?.content)
        assertEquals("stop_presenter", parse(DaemonWireBuilder.stopPresenter(7))["op"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesStartInstanceDesktopPayloadExactWireKeys() {
        val cfg = InstanceConfig(
            id = 2,
            name = "ubuntu-dev",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 8,
            imagePath = "/data/user/0/io.github.beingnoability.aegisbox/files/vault/instances/inst_2/rootfs.img",
            deltaImagePath = "/data/user/0/io.github.beingnoability.aegisbox/files/vault/instances/inst_2/delta.img",
            hasCheckpoint = true,
            hostSocketDir = "/data/user/0/io.github.beingnoability.aegisbox/cache/run/ct_2",
            gpuMode = "track1_adreno_turnip",
            sudoPolicy = "require_token",
            powerProfile = "performance",
            enableOciCtl = true,
        )
        val obj = parse(
            DaemonWireBuilder.startInstance(
                cfg = cfg,
                dnsPort = 54321,
                helperBinDir = "/data/app/lib/arm64",
                audioToken = "aud_tok",
                driverOverlayDir = "/data/user/0/io.github.beingnoability.aegisbox/files/vault/drivers/turnip",
                sudoToken = "sudo_tok",
                proxyUrl = "http://aegis:pw@127.0.0.1:44444",
                ociCtlToken = "ctl_tok",
                netRelaySockPath = "/data/user/0/io.github.beingnoability.aegisbox/cache/run/net_relay.sock",
                netRelayToken = "relay_tok_64",
                publishedPorts = listOf(OciPortConfig(2222, 2222, "tcp", bindLan = false)),
            )
        )
        assertEquals("start_instance", obj["op"]?.jsonPrimitive?.content)
        assertEquals(2, obj["id"]?.jsonPrimitive?.int)
        assertEquals("ubuntu-dev", obj["name"]?.jsonPrimitive?.content)
        assertEquals(cfg.imagePath, obj["image_path"]?.jsonPrimitive?.content)
        assertEquals(cfg.deltaImagePath, obj["overlay_delta_path"]?.jsonPrimitive?.content)
        assertEquals(cfg.hostSocketDir, obj["host_socket_dir"]?.jsonPrimitive?.content)
        assertEquals("track1_adreno_turnip", obj["gpu_mode"]?.jsonPrimitive?.content)
        assertEquals("require_token", obj["sudo_policy"]?.jsonPrimitive?.content)
        assertEquals("performance", obj["power_profile"]?.jsonPrimitive?.content)
        assertEquals(54321, obj["app_dns_port"]?.jsonPrimitive?.int)
        assertEquals("/data/app/lib/arm64", obj["helper_bin_dir"]?.jsonPrimitive?.content)
        assertEquals("aud_tok", obj["audio_token"]?.jsonPrimitive?.content)
        assertEquals("sudo_tok", obj["sudo_token"]?.jsonPrimitive?.content)
        assertEquals("http://aegis:pw@127.0.0.1:44444", obj["proxy_url"]?.jsonPrimitive?.content)
        assertEquals("/data/user/0/io.github.beingnoability.aegisbox/cache/run/net_relay.sock", obj["net_relay_sock_path"]?.jsonPrimitive?.content)
        assertEquals("relay_tok_64", obj["net_relay_token"]?.jsonPrimitive?.content)
        assertEquals(true, obj["enable_oci_ctl"]?.jsonPrimitive?.boolean)
        assertEquals("ctl_tok", obj["oci_ctl_token"]?.jsonPrimitive?.content)
        assertEquals("C.UTF-8", obj["locale"]?.jsonPrimitive?.content)
        assertEquals("transparent", obj["desktop_network_mode"]?.jsonPrimitive?.content)
        val pub0 = obj["published_ports"]!!.jsonArray.single().jsonObject
        assertEquals(2222, pub0["host_port"]?.jsonPrimitive?.int)
        assertEquals(2222, pub0["container_port"]?.jsonPrimitive?.int)
        assertEquals("tcp", pub0["protocol"]?.jsonPrimitive?.content)
        assertEquals(false, pub0["bind_lan"]?.jsonPrimitive?.boolean)
        // Legacy removed fields MUST NEVER appear on the wire!
        assertFalse(obj.containsKey("enable_gpu_passthrough"))
        assertFalse(obj.containsKey("enable_systemd"))
        assertFalse(obj.containsKey("oci"))
    }

    @Test
    fun serializesStartOciContainerWithPodVolumesPortsHealthcheckAndNetRelay() {
        val cfg = OciContainerConfig(
            id = 100,
            name = "web-cache",
            imageRef = "redis:7-alpine",
            sizeGb = 2,
            imagePath = "/vault/instances/inst_100/rootfs.img",
            hostSocketDir = "/cache/run/ct_100",
            ociUidBase = 200_008_000,
            entrypoint = listOf("docker-entrypoint.sh"),
            cmd = listOf("redis-server"),
            env = listOf("MODE=prod"),
            workingDir = "/data",
            user = "redis",
            networkMode = "isolated_net_ns",
            ports = listOf(OciPortConfig(16379, 6379, "udp", bindLan = true)),
            volumes = listOf(OciVolumeMountConfig("redis_data", "/data", readOnly = false)),
            memoryLimitMb = 256,
            powerProfile = "server",
            restartPolicy = "unless_stopped",
            podId = "pod_web",
            serviceName = "cache",
            healthcheck = OciHealthCheckConfig(
                testCmd = listOf("redis-cli", "ping"),
                tcpPort = null,
                intervalSecs = 10,
                timeoutSecs = 3,
                startPeriodSecs = 5,
                retries = 3,
            ),
        )
        val obj = parse(
            DaemonWireBuilder.startOciContainer(
                cfg = cfg,
                dnsPort = 55555,
                helperBinDir = "/lib/arm64",
                volumePathResolver = { "/vault/volumes/$it.img" },
                resolvedEnv = listOf("MODE=prod", "REDIS_PASSWORD=secret"),
                proxyUrl = "http://aegis:pw@127.0.0.1:44444",
                netRelaySockPath = "/cache/run/net_relay.sock",
                netRelayToken = "relay_tok",
            )
        )
        assertEquals("start_instance", obj["op"]?.jsonPrimitive?.content)
        assertEquals("track3_software", obj["gpu_mode"]?.jsonPrimitive?.content)
        assertEquals("disabled", obj["sudo_policy"]?.jsonPrimitive?.content)
        assertEquals(256L, obj["memory_limit_mb"]?.jsonPrimitive?.long)
        assertEquals("/cache/run/net_relay.sock", obj["net_relay_sock_path"]?.jsonPrimitive?.content)
        assertEquals("relay_tok", obj["net_relay_token"]?.jsonPrimitive?.content)
        assertFalse("OCI start_instance must NEVER send locale", obj.containsKey("locale"))

        val oci = obj["oci"]!!.jsonObject
        assertEquals(200_008_000, oci["oci_uid_base"]?.jsonPrimitive?.int)
        assertEquals("isolated_net_ns", oci["network_mode"]?.jsonPrimitive?.content)
        assertEquals("unless_stopped", oci["restart_policy"]?.jsonPrimitive?.content)
        assertEquals("pod_web", oci["pod_id"]?.jsonPrimitive?.content)
        assertEquals("cache", oci["service_name"]?.jsonPrimitive?.content)
        assertEquals("/data", oci["working_dir"]?.jsonPrimitive?.content)
        assertEquals("redis", oci["user"]?.jsonPrimitive?.content)

        val port = oci["ports"]!!.jsonArray[0].jsonObject
        assertEquals(16379, port["host_port"]?.jsonPrimitive?.int)
        assertEquals(6379, port["container_port"]?.jsonPrimitive?.int)
        assertEquals("udp", port["protocol"]?.jsonPrimitive?.content)
        assertEquals(true, port["bind_lan"]?.jsonPrimitive?.boolean)

        val vol = oci["volumes"]!!.jsonArray[0].jsonObject
        assertEquals("redis_data", vol["volume_name"]?.jsonPrimitive?.content)
        assertEquals("/vault/volumes/redis_data.img", vol["volume_image_path"]?.jsonPrimitive?.content)
        assertEquals("/data", vol["target_path"]?.jsonPrimitive?.content)
        assertEquals(false, vol["read_only"]?.jsonPrimitive?.boolean)

        val hc = oci["healthcheck"]!!.jsonObject
        assertEquals(listOf("redis-cli", "ping"), hc["test_cmd"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(10, hc["interval_secs"]?.jsonPrimitive?.int)
        assertEquals(3, hc["timeout_secs"]?.jsonPrimitive?.int)
        assertEquals(5, hc["start_period_secs"]?.jsonPrimitive?.int)
        assertEquals(3, hc["retries"]?.jsonPrimitive?.int)
    }

    @Test
    fun serializesCreatePodStopPodAndUpdateNetRelayExactWireKeys() {
        val cp = parse(
            DaemonWireBuilder.createPod(
                podId = "pod_demo",
                name = "demo",
                dnsPort = 53000,
                proxyUrl = "http://aegis:pw@127.0.0.1:41000",
                netRelaySockPath = "/run/net_relay.sock",
                netRelayToken = "tok64",
            )
        )
        assertEquals("create_pod", cp["op"]?.jsonPrimitive?.content)
        assertEquals("pod_demo", cp["pod_id"]?.jsonPrimitive?.content)
        assertEquals("demo", cp["name"]?.jsonPrimitive?.content)
        assertEquals(53000, cp["app_dns_port"]?.jsonPrimitive?.int)
        assertEquals("/run/net_relay.sock", cp["net_relay_sock_path"]?.jsonPrimitive?.content)
        assertEquals("tok64", cp["net_relay_token"]?.jsonPrimitive?.content)

        val sp = parse(DaemonWireBuilder.stopPod("pod_demo"))
        assertEquals("stop_pod", sp["op"]?.jsonPrimitive?.content)
        assertEquals("pod_demo", sp["pod_id"]?.jsonPrimitive?.content)

        val nr = parse(DaemonWireBuilder.updateNetRelay("/run/net_relay.sock", "tok64"))
        assertEquals("update_net_relay", nr["op"]?.jsonPrimitive?.content)
        assertEquals("/run/net_relay.sock", nr["sock_path"]?.jsonPrimitive?.content)
        assertEquals("tok64", nr["token"]?.jsonPrimitive?.content)

        val vb = parse(DaemonWireBuilder.updateVpnProxyBridge("/run/vpn_proxy.sock", "tok64"))
        assertEquals("update_vpn_proxy_bridge", vb["op"]?.jsonPrimitive?.content)
        assertEquals("/run/vpn_proxy.sock", vb["sock_path"]?.jsonPrimitive?.content)
        assertEquals("tok64", vb["token"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesApplyOciLayersAndFormatVolumeExactWireKeys() {
        val apply = parse(
            DaemonWireBuilder.applyOciLayers(
                imagePath = "/vault/inst_100/rootfs.img",
                layers = listOf("sha256:abc" to "/vault/blobs/abc"),
                instId = 100,
                ociUidBase = 200_008_000,
            )
        )
        assertEquals("apply_oci_layers", apply["op"]?.jsonPrimitive?.content)
        assertEquals("/vault/inst_100/rootfs.img", apply["image_path"]?.jsonPrimitive?.content)
        assertEquals(100, apply["inst_id"]?.jsonPrimitive?.int)
        assertEquals(200_008_000, apply["oci_uid_base"]?.jsonPrimitive?.int)
        val layer0 = apply["layers"]!!.jsonArray[0].jsonObject
        assertEquals("sha256:abc", layer0["digest"]?.jsonPrimitive?.content)
        assertEquals("/vault/blobs/abc", layer0["blob_path"]?.jsonPrimitive?.content)

        val fv = parse(DaemonWireBuilder.formatVolume("pg_data", "/vault/volumes/pg_data.img"))
        assertEquals("format_volume", fv["op"]?.jsonPrimitive?.content)
        assertEquals("pg_data", fv["volume_name"]?.jsonPrimitive?.content)
        assertEquals("/vault/volumes/pg_data.img", fv["volume_image_path"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesLaunchPresenterAndExecCommandExactWireKeys() {
        val lp = parse(
            DaemonWireBuilder.launchPresenter(
                id = 1,
                displaySockPath = "/cache/run/ct_1/display.sock",
                presenterBin = "/lib/arm64/libaegis_presenter.so",
                width = 1920,
                height = 1080,
                token = "disp_tok",
                testPattern = false,
                refreshHz = 120,
            )
        )
        assertEquals("launch_presenter", lp["op"]?.jsonPrimitive?.content)
        assertEquals(1, lp["id"]?.jsonPrimitive?.int)
        assertEquals("/cache/run/ct_1/display.sock", lp["display_sock_path"]?.jsonPrimitive?.content)
        assertEquals("/lib/arm64/libaegis_presenter.so", lp["presenter_bin"]?.jsonPrimitive?.content)
        assertEquals(1920, lp["width"]?.jsonPrimitive?.int)
        assertEquals(1080, lp["height"]?.jsonPrimitive?.int)
        assertEquals("disp_tok", lp["token"]?.jsonPrimitive?.content)
        assertEquals(false, lp["test_pattern"]?.jsonPrimitive?.boolean)
        assertEquals(120, lp["refresh_hz"]?.jsonPrimitive?.int)

        val ex = parse(DaemonWireBuilder.execCommand(1, laneB = true, argv = listOf("/bin/sh", "-c", "id"), cwd = "/root"))
        assertEquals("exec_command", ex["op"]?.jsonPrimitive?.content)
        assertEquals(1, ex["id"]?.jsonPrimitive?.int)
        assertEquals(true, ex["lane_b"]?.jsonPrimitive?.boolean)
        assertEquals(listOf("/bin/sh", "-c", "id"), ex["argv"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("/root", ex["cwd"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesStorageCheckpointExchangeBackupAndPtyOpsExactWireKeys() {
        val fmt = parse(DaemonWireBuilder.formatExt4("/v/rootfs.img", "linux"))
        assertEquals("format_ext4", fmt["op"]?.jsonPrimitive?.content)
        assertEquals("/v/rootfs.img", fmt["image_path"]?.jsonPrimitive?.content)
        assertEquals(1, fmt["reserved_blocks_pct"]?.jsonPrimitive?.int)

        val rsz = parse(DaemonWireBuilder.resizeInstanceRootfs(1, "/v/rootfs.img", 64))
        assertEquals("resize_image", rsz["op"]?.jsonPrimitive?.content)
        assertEquals(64, rsz["new_size_gb"]?.jsonPrimitive?.int)
        assertEquals("instance_rootfs", rsz["target"]!!.jsonObject["kind"]?.jsonPrimitive?.content)

        val tv = parse(DaemonWireBuilder.trimOciVolume("pg", "/v/pg.img"))
        assertEquals("trim_image", tv["op"]?.jsonPrimitive?.content)
        assertEquals("oci_volume", tv["target"]!!.jsonObject["kind"]?.jsonPrimitive?.content)

        val ext = parse(DaemonWireBuilder.extractRootfs("/v/rootfs.img", "/v/a.tar.gz", 3, "aegis"))
        assertEquals("extract_rootfs", ext["op"]?.jsonPrimitive?.content)
        assertEquals(3, ext["inst_id"]?.jsonPrimitive?.int)

        val pty = parse(DaemonWireBuilder.openPty(1, "/cache/pty_1.sock", 100, 30, "/bin/sh"))
        assertEquals("open_pty", pty["op"]?.jsonPrimitive?.content)
        assertEquals("/cache/pty_1.sock", pty["pty_socket_path"]?.jsonPrimitive?.content)
        assertEquals(100, pty["cols"]?.jsonPrimitive?.int)
        assertEquals(30, pty["rows"]?.jsonPrimitive?.int)

        val cc = parse(DaemonWireBuilder.createCheckpoint("/v/delta.img", "ov_1"))
        assertEquals("create_checkpoint", cc["op"]?.jsonPrimitive?.content)
        assertEquals("/v/delta.img", cc["delta_path"]?.jsonPrimitive?.content)

        val cm = parse(DaemonWireBuilder.commitCheckpoint(1, "/v/rootfs.img", "/v/delta.img"))
        assertEquals("commit_checkpoint", cm["op"]?.jsonPrimitive?.content)

        val ce = parse(DaemonWireBuilder.copyExchangeFile(1, "/cache/x.txt", "x.txt"))
        assertEquals("copy_exchange_file", ce["op"]?.jsonPrimitive?.content)
        assertEquals("x.txt", ce["guest_filename"]?.jsonPrimitive?.content)

        val up = parse(DaemonWireBuilder.updateProxyUrl(1, null))
        assertEquals("update_proxy_url", up["op"]?.jsonPrimitive?.content)
        assertFalse(up.containsKey("proxy_url"))

        val pp = parse(DaemonWireBuilder.setPowerProfile(1, "server"))
        assertEquals("set_power_profile", pp["op"]?.jsonPrimitive?.content)
        assertEquals("server", pp["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesExportAndImportBackupExactWireKeys() {
        val cfg = InstanceConfig(
            id = 4,
            name = "debian",
            distro = "Debian 13",
            sizeGb = 8,
            imagePath = "/v/inst_4/rootfs.img",
            gpuMode = "track2_virgl_venus",
            sudoPolicy = "passwordless",
        )
        val exp = parse(DaemonWireBuilder.exportBackup(cfg, "/cache/backup_1.sock", "tok64"))
        assertEquals("export_backup", exp["op"]?.jsonPrimitive?.content)
        assertEquals(4, exp["id"]?.jsonPrimitive?.int)
        assertEquals("/cache/backup_1.sock", exp["backup_sock_path"]?.jsonPrimitive?.content)
        assertEquals("track2_virgl_venus", exp["gpu_mode"]?.jsonPrimitive?.content)
        assertEquals("passwordless", exp["sudo_policy"]?.jsonPrimitive?.content)

        val imp = parse(DaemonWireBuilder.importBackup("/v/inst_5/rootfs.img", "/cache/backup_2.sock", "tok64"))
        assertEquals("import_backup", imp["op"]?.jsonPrimitive?.content)
        assertEquals("/v/inst_5/rootfs.img", imp["image_path"]?.jsonPrimitive?.content)
    }

    @Test
    fun decodesControlResponseInstancesPodsExecAndBackupManifest() {
        val raw = """
            {
              "status": "ok",
              "message": "done",
              "instances": [
                {
                  "id": 100,
                  "name": "demo-cache",
                  "state": "Running",
                  "lane_a_uid": 60100,
                  "security_tier": "L3LandlockV6",
                  "leader_pid": 4321,
                  "task_count": 3,
                  "memory_bytes": 16777216,
                  "is_oci": true,
                  "oci_network_mode": "isolated_net_ns",
                  "oci_uid_base": 200008000,
                  "oci_pod_id": "pod_demo",
                  "oci_service_name": "cache",
                  "transparent_net_active": true,
                  "desktop_network_mode": "transparent",
                  "mirrored_ports": [{"port": 5173, "conflict": false}, {"port": 8080, "conflict": true}],
                  "oci_health_status": "healthy",
                  "oci_health_failing_streak": 0
                }
              ],
              "pods": [
                {
                  "pod_id": "pod_demo",
                  "name": "demo",
                  "holder_pid": 4300,
                  "member_ids": [100],
                  "service_hosts": ["cache"],
                  "transparent_net_active": true
                }
              ],
              "exec": {
                "exit_code": 0,
                "stdout": "uid=60001\n",
                "stderr": ""
              },
              "backup_manifest": {
                "format_version": 1,
                "aegisbox_version": "1.0.0",
                "name": "ubuntu",
                "distro": "Ubuntu 24.04.5 LTS",
                "arch": "aarch64",
                "size_gb": 8,
                "block_size": 4096,
                "source_page_size": 16384,
                "gpu_mode": "auto",
                "sudo_policy": "passwordless",
                "rootfs_logical_bytes": 8589934592,
                "rootfs_sha256": "deadbeef",
                "created_utc": "2026-12-28T00:00:00Z"
              }
            }
        """.trimIndent()
        val resp = DaemonWireBuilder.decodeResponse(raw)
        assertEquals("ok", resp.status)
        val inst = resp.instances!!.single().toDomain()
        assertEquals(100, inst.id)
        assertEquals("Running", inst.state)
        assertEquals("L3LandlockV6", inst.securityTier)
        assertTrue(inst.isOci)
        assertTrue(inst.transparentNetActive)
        assertEquals("transparent", inst.desktopNetworkMode)
        assertEquals(listOf(MirroredPortEntry(5173, false), MirroredPortEntry(8080, true)), inst.mirroredPorts)
        assertEquals("healthy", inst.ociHealthStatus)
        assertEquals("pod_demo", inst.ociPodId)

        val pod = resp.pods!!.single().toDomain()
        assertEquals("pod_demo", pod.podId)
        assertEquals(listOf("cache"), pod.serviceHosts)
        assertTrue(pod.transparentNetActive)

        val exec = resp.exec!!.toDomain()
        assertEquals(0, exec.exitCode)
        assertEquals("uid=60001\n", exec.stdout)

        val manifest = resp.backupManifest!!
        assertEquals(16384L, manifest.sourcePageSize)
        assertEquals("deadbeef", manifest.rootfsSha256)
    }

    @Test
    fun decodesControlResponseErrVariantCleanly() {
        val resp = DaemonWireBuilder.decodeResponse("""{"status":"err","code":"EINVAL","message":"bad pod"}""")
        assertEquals("err", resp.status)
        assertEquals("EINVAL", resp.code)
        assertEquals("bad pod", resp.message)
        assertNull(resp.instances)
        assertNotNull(resp.message)
    }

    @Test
    fun crossLanguageGoldenRpcContractMatchesRustAegisProto() {
        val candidates = listOf(
            java.io.File("../docs/contracts/golden_rpc.json"),
            java.io.File("../../docs/contracts/golden_rpc.json"),
            java.io.File("docs/contracts/golden_rpc.json"),
        )
        val goldenFile = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate docs/contracts/golden_rpc.json from ${java.io.File(".").absolutePath}")
        val root = Json.parseToJsonElement(goldenFile.readText()).jsonObject

        val reqs = root["requests"]!!.jsonObject
        assertEquals(reqs["auth"]!!.jsonObject, parse(DaemonWireBuilder.auth("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")))
        assertEquals(reqs["probe"]!!.jsonObject, parse(DaemonWireBuilder.probe()))
        assertEquals(reqs["list_instances"]!!.jsonObject, parse(DaemonWireBuilder.listInstances()))
        assertEquals(reqs["list_pods"]!!.jsonObject, parse(DaemonWireBuilder.listPods()))
        assertEquals(
            reqs["update_vpn_proxy_bridge"]!!.jsonObject,
            parse(
                DaemonWireBuilder.updateVpnProxyBridge(
                    sockPath = "/data/user/0/io.github.beingnoability.aegisbox/cache/run/vpn_proxy.sock",
                    token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                )
            )
        )
        assertEquals(
            reqs["update_host_network_state"]!!.jsonObject,
            parse(
                DaemonWireBuilder.updateHostNetworkState(
                    hasIpv6 = true,
                    networkGeneration = 3L,
                    systemHttpProxy = "http://192.168.1.2:8080",
                )
            )
        )
        assertEquals(
            reqs["update_published_ports"]!!.jsonObject,
            parse(
                DaemonWireBuilder.updatePublishedPorts(
                    id = 1,
                    ports = listOf(OciPortConfig(2222, 2222, "tcp", bindLan = true)),
                )
            )
        )
        assertEquals(
            reqs["update_instance_locale"]!!.jsonObject,
            parse(DaemonWireBuilder.updateInstanceLocale(1, DistroLocaleScripts.LOCALE_ZH_CN)),
        )
        assertEquals(
            reqs["start_desktop"]!!.jsonObject["locale"]?.jsonPrimitive?.content,
            DistroLocaleScripts.LOCALE_ZH_CN,
        )
        assertEquals(
            "transparent",
            reqs["start_desktop"]!!.jsonObject["desktop_network_mode"]?.jsonPrimitive?.content,
        )
        assertEquals(
            2222,
            reqs["start_desktop"]!!.jsonObject["published_ports"]!!.jsonArray.single().jsonObject["host_port"]?.jsonPrimitive?.int,
        )
        assertFalse(
            "Golden start_oci fixture must not contain locale",
            reqs["start_oci"]!!.jsonObject.containsKey("locale"),
        )
        assertEquals(
            reqs["create_pod"]!!.jsonObject,
            parse(
                DaemonWireBuilder.createPod(
                    podId = "pod_web",
                    name = "web-stack",
                    netRelaySockPath = "/data/user/0/io.github.beingnoability.aegisbox/cache/run/net_relay.sock",
                    netRelayToken = "relay_tok_64",
                    proxyUrl = "http://aegis:pw@127.0.0.1:44444",
                    dnsPort = 54321,
                )
            )
        )
        assertEquals(
            reqs["apply_oci_layers"]!!.jsonObject,
            parse(
                DaemonWireBuilder.applyOciLayers(
                    imagePath = "/data/user/0/io.github.beingnoability.aegisbox/files/vault/instances/inst_100/rootfs.img",
                    layers = listOf(
                        Pair(
                            "sha256:aaaa",
                            "/data/user/0/io.github.beingnoability.aegisbox/files/vault/oci_cache/blobs/sha256/aaaa",
                        )
                    ),
                    instId = 100,
                    ociUidBase = 200_008_000,
                )
            )
        )
        assertEquals(
            reqs["resize_instance"]!!.jsonObject,
            parse(
                DaemonWireBuilder.resizeInstanceRootfs(
                    id = 1,
                    imagePath = "/data/user/0/io.github.beingnoability.aegisbox/files/vault/instances/inst_1/rootfs.img",
                    newSizeGb = 64,
                )
            )
        )
        assertEquals(
            reqs["trim_volume"]!!.jsonObject,
            parse(
                DaemonWireBuilder.trimOciVolume(
                    volumeName = "redis_data",
                    volumeImagePath = "/data/user/0/io.github.beingnoability.aegisbox/files/vault/volumes/redis_data.img",
                )
            )
        )
        assertEquals(
            reqs["exec_stream"]!!.jsonObject,
            parse(
                DaemonWireBuilder.execStream(
                    id = 1,
                    laneB = true,
                    argv = listOf("/bin/sh", "-c", "echo installing"),
                    cwd = "/",
                    streamSocketPath = "/data/user/0/io.github.beingnoability.aegisbox/cache/run/exec_1.sock",
                    token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    exclusive = true,
                )
            )
        )
        assertEquals(reqs["refresh_xlorie_xkb"]!!.jsonObject, parse(DaemonWireBuilder.refreshXlorieXkb(1)))
        assertEquals(reqs["list_exchange_files"]!!.jsonObject, parse(DaemonWireBuilder.listExchangeFiles(1)))
        assertEquals(
            reqs["export_exchange_file"]!!.jsonObject,
            parse(
                DaemonWireBuilder.exportExchangeFile(
                    id = 1,
                    guestFilename = "report.pdf",
                    exportSockPath = "/data/user/0/io.github.beingnoability.aegisbox/cache/run/exchange_export_1.sock",
                    token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                )
            )
        )

        val resps = root["responses"]!!.jsonObject
        val okResp = DaemonWireBuilder.decodeResponse(resps["ok_full"]!!.toString())
        assertEquals("ok", okResp.status)
        assertEquals("report.pdf", okResp.exchangeFiles!!.single().name)
        assertEquals(4096L, okResp.exchangeExport!!.bytesExported)
        val goldenInst = okResp.instances!!.single().toDomain()
        assertEquals("web-cache", goldenInst.name)
        assertTrue(goldenInst.transparentNetActive)
        assertEquals("transparent", goldenInst.desktopNetworkMode)
        assertEquals(listOf(MirroredPortEntry(5173, false)), goldenInst.mirroredPorts)
        assertEquals(134217728L, goldenInst.diskUsedBytes)
        assertEquals(2147483648L, goldenInst.diskLogicalBytes)
        assertFalse(goldenInst.storageGuardFrozen)
        val goldenStorage = okResp.storageResult!!.toDomain()
        assertEquals(68719476736L, goldenStorage.logicalBytes)
        assertEquals(536870912L, goldenStorage.allocatedBytes)
        assertEquals(67108864L, goldenStorage.reclaimedBytes)
        val goldenPod = okResp.pods!!.single().toDomain()
        assertEquals("pod_web", goldenPod.podId)
        assertEquals(4321, goldenPod.holderPid)
        assertTrue(goldenPod.transparentNetActive)
        assertEquals("ok\n", okResp.exec!!.toDomain().stdout)

        val errResp = DaemonWireBuilder.decodeResponse(resps["err_sample"]!!.toString())
        assertEquals("err", errResp.status)
        assertEquals("EINVAL", errResp.code)
    }

    @Test
    fun serializesExchangeListExportAndTimezoneFieldsMatchingAegisProto() {
        val listReq = parse(DaemonWireBuilder.listExchangeFiles(3))
        assertEquals("list_exchange_files", listReq["op"]?.jsonPrimitive?.content)
        assertEquals(3, listReq["id"]?.jsonPrimitive?.int)

        val expReq = parse(
            DaemonWireBuilder.exportExchangeFile(
                id = 3,
                guestFilename = "report.pdf",
                exportSockPath = "/cache/run/xchg_export_1.sock",
                token = "a".repeat(64),
            )
        )
        assertEquals("export_exchange_file", expReq["op"]?.jsonPrimitive?.content)
        assertEquals(3, expReq["id"]?.jsonPrimitive?.int)
        assertEquals("report.pdf", expReq["guest_filename"]?.jsonPrimitive?.content)
        assertEquals("/cache/run/xchg_export_1.sock", expReq["export_sock_path"]?.jsonPrimitive?.content)
        assertEquals("a".repeat(64), expReq["token"]?.jsonPrimitive?.content)

        val listResp = DaemonWireBuilder.decodeResponse(
            """{"status":"ok","exchange_files":[{"name":"notes.txt","size_bytes":128,"modified_epoch_secs":1735466859}]}"""
        )
        val files = listResp.exchangeFiles!!
        assertEquals(1, files.size)
        assertEquals("notes.txt", files[0].name)
        assertEquals(128L, files[0].sizeBytes)
        assertEquals(1735466859L, files[0].modifiedEpochSecs)

        val expResp = DaemonWireBuilder.decodeResponse(
            """{"status":"ok","exchange_export":{"guest_filename":"report.pdf","bytes_exported":4096}}"""
        )
        assertEquals("report.pdf", expResp.exchangeExport?.guestFilename)
        assertEquals(4096L, expResp.exchangeExport?.bytesExported)

        // StartInstance timezone + POSIX.1-2008 bracketed inverted-sign TZ verification
        assertEquals("<+08>-8", HostTimezoneHelper.formatPosixTzOffsetMs(8 * 3600 * 1000))
        assertEquals("<-05>5", HostTimezoneHelper.formatPosixTzOffsetMs(-5 * 3600 * 1000))
        assertEquals("<+0530>-5:30", HostTimezoneHelper.formatPosixTzOffsetMs((5 * 3600 + 30 * 60) * 1000))
        assertEquals("<-0330>3:30", HostTimezoneHelper.formatPosixTzOffsetMs(-(3 * 3600 + 30 * 60) * 1000))
        assertEquals("UTC0", HostTimezoneHelper.formatPosixTzOffsetMs(0))

        val cfg = InstanceConfig(id = 1, name = "alpine", distro = "Alpine", sizeGb = 8, imagePath = "/v/r.img", hostSocketDir = "/c/ct_1")
        val startReq = parse(
            DaemonWireBuilder.startInstance(
                cfg = cfg,
                dnsPort = 53000,
                helperBinDir = "/lib/arm64",
                timezone = "Asia/Shanghai",
                tzPosix = "<+08>-8",
            )
        )
        assertEquals("Asia/Shanghai", startReq["timezone"]?.jsonPrimitive?.content)
        assertEquals("<+08>-8", startReq["tz_posix"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesLaunchPresenterDpiAndOpenPtyAutoShellMatchingAegisProto() {
        val lpDefault = parse(
            DaemonWireBuilder.launchPresenter(
                id = 1,
                displaySockPath = "/cache/run/ct_1/display.sock",
                presenterBin = "/lib/arm64/libaegis_presenter.so",
                width = 1984,
                height = 892,
                token = "disp_tok",
            ),
        )
        assertEquals(96, lpDefault["dpi"]?.jsonPrimitive?.int)

        val lpNative = parse(
            DaemonWireBuilder.launchPresenter(
                id = 1,
                displaySockPath = "/cache/run/ct_1/display.sock",
                presenterBin = "/lib/arm64/libaegis_presenter.so",
                width = 2480,
                height = 1116,
                token = "disp_tok",
                testPattern = false,
                refreshHz = 120,
                dpi = 168,
            ),
        )
        assertEquals(2480, lpNative["width"]?.jsonPrimitive?.int)
        assertEquals(1116, lpNative["height"]?.jsonPrimitive?.int)
        assertEquals(120, lpNative["refresh_hz"]?.jsonPrimitive?.int)
        assertEquals(168, lpNative["dpi"]?.jsonPrimitive?.int)

        val ptyAuto = parse(DaemonWireBuilder.openPty(1, "/cache/pty_1.sock", 100, 30))
        assertEquals("open_pty", ptyAuto["op"]?.jsonPrimitive?.content)
        assertFalse("Default openPty must omit shell so pty.rs auto-detects /etc/passwd", ptyAuto.containsKey("shell"))
    }

    @Test
    fun serializesUpdateInstanceLocaleAndDesktopLocaleExactWireKeys() {
        val updZh = parse(DaemonWireBuilder.updateInstanceLocale(1, DistroLocaleScripts.LOCALE_ZH_CN))
        assertEquals("update_instance_locale", updZh["op"]?.jsonPrimitive?.content)
        assertEquals(1, updZh["id"]?.jsonPrimitive?.int)
        assertEquals("zh_CN.UTF-8", updZh["locale"]?.jsonPrimitive?.content)

        val updNull = parse(DaemonWireBuilder.updateInstanceLocale(2, null))
        assertEquals("update_instance_locale", updNull["op"]?.jsonPrimitive?.content)
        assertEquals(2, updNull["id"]?.jsonPrimitive?.int)
        assertFalse("Null locale must be omitted on wire", updNull.containsKey("locale"))

        val zhCfg = InstanceConfig(
            id = 1,
            name = "ubuntu-zh",
            distro = "Ubuntu 24.04.5 LTS",
            sizeGb = 8,
            imagePath = "/v/r.img",
            hostSocketDir = "/c/ct_1",
            guestLocale = DistroLocaleScripts.LOCALE_ZH_CN,
        )
        val startZh = parse(DaemonWireBuilder.startInstance(zhCfg, dnsPort = 53000, helperBinDir = "/lib/arm64"))
        assertEquals("zh_CN.UTF-8", startZh["locale"]?.jsonPrimitive?.content)
    }

    @Test
    fun serializesHostNetworkStatePublishedPortsAndDecodesProbeReportWireTproxyFlags() {
        val noProxy = parse(DaemonWireBuilder.updateHostNetworkState(hasIpv6 = false, networkGeneration = 7L, systemHttpProxy = null))
        assertEquals("update_host_network_state", noProxy["op"]?.jsonPrimitive?.content)
        assertEquals(false, noProxy["has_ipv6"]?.jsonPrimitive?.boolean)
        assertEquals(7L, noProxy["network_generation"]?.jsonPrimitive?.long)
        assertFalse("Null system_http_proxy must be omitted on wire", noProxy.containsKey("system_http_proxy"))

        val withProxy = parse(DaemonWireBuilder.updateHostNetworkState(hasIpv6 = true, networkGeneration = 8L, systemHttpProxy = "http://192.168.1.2:8080"))
        assertEquals("http://192.168.1.2:8080", withProxy["system_http_proxy"]?.jsonPrimitive?.content)

        val ports = parse(
            DaemonWireBuilder.updatePublishedPorts(
                id = 2,
                ports = listOf(OciPortConfig(2202, 2202, "tcp", bindLan = true)),
            )
        )
        assertEquals("update_published_ports", ports["op"]?.jsonPrimitive?.content)
        assertEquals(2, ports["id"]?.jsonPrimitive?.int)
        assertEquals(1, ports["ports"]!!.jsonArray.size)

        val probeWire = DaemonJson.decodeFromString<ProbeReportWire>(
            """{"kernel_release":"6.6.30","has_netns_tproxy":true,"has_netns_tproxy_v6":true,"daemon_protocol_rev":6,"daemon_exe_deleted":false}"""
        )
        assertTrue(probeWire.hasNetnsTproxy)
        assertTrue(probeWire.hasNetnsTproxyV6)
        assertEquals(6, probeWire.daemonProtocolRev)
        assertFalse(probeWire.daemonExeDeleted)
    }
}
