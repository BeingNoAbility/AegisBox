package io.github.beingnoability.aegisbox.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.beingnoability.aegisbox.core.InstanceConfig
import io.github.beingnoability.aegisbox.core.LiveInstanceStatus
import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciImageRecord
import io.github.beingnoability.aegisbox.core.OciPodRecord
import io.github.beingnoability.aegisbox.core.OciVolumeConfig
import io.github.beingnoability.aegisbox.ui.linux.InstanceDetailScreen
import io.github.beingnoability.aegisbox.ui.linux.LinuxInstanceCard
import io.github.beingnoability.aegisbox.ui.oci.ComposeEditorScreen
import io.github.beingnoability.aegisbox.ui.oci.CreateVolumeDialog
import io.github.beingnoability.aegisbox.ui.oci.OciContainerCard
import io.github.beingnoability.aegisbox.ui.oci.OciContainerFormScreen
import io.github.beingnoability.aegisbox.ui.oci.OciImageCard
import io.github.beingnoability.aegisbox.ui.oci.OciPodGroupCard
import io.github.beingnoability.aegisbox.ui.oci.OciVolumeCard
import io.github.beingnoability.aegisbox.ui.settings.GraphicsDriversSettingsScreen
import io.github.beingnoability.aegisbox.ui.settings.SettingsTab
import io.github.beingnoability.aegisbox.ui.theme.AegisBoxTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AegisSafetyConfirmationsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun sampleLinux(hasCheckpoint: Boolean = false) = InstanceConfig(
        id = 1,
        name = "ubuntu-dev",
        distro = "Ubuntu 24.04",
        sizeGb = 8,
        hasCheckpoint = hasCheckpoint,
    )

    private fun sampleImage(id: String = "img1", ref: String = "nginx:alpine") = OciImageRecord(
        id = id,
        reference = ref,
        arch = "arm64",
        configDigest = "sha256:cfg",
        layerDigests = listOf("sha256:l1"),
        entrypoint = emptyList(),
        cmd = listOf("nginx", "-g", "daemon off;"),
        env = emptyList(),
        workingDir = "/",
        user = "",
        exposedPorts = listOf(80),
        totalBytes = 12L * 1024 * 1024,
    )

    private fun sampleContainer() = OciContainerConfig(
        id = 101,
        name = "web-edge",
        imageRef = "nginx:alpine",
        sizeGb = 2,
        ociUidBase = 200_008_000,
    )

    @Test
    fun p0_1_deleteLinuxInstanceRequiresConfirmation() {
        var deleteCount = 0
        rule.setContent {
            AegisBoxTheme {
                LinuxInstanceCard(
                    cfg = sampleLinux(),
                    live = null,
                    daemonConnected = true,
                    busy = false,
                    onStart = {},
                    onStop = {},
                    onDesktop = {},
                    onTerminal = {},
                    onOpenDetails = {},
                    onSendFile = {},
                    onToggleFreeze = {},
                    onDelete = { deleteCount++ },
                )
            }
        }

        rule.onNodeWithTag("linux_card_more_1").performClick()
        rule.onNodeWithTag("linux_card_delete_1").performClick()
        rule.onNodeWithTag("delete_linux_1_dialog").assertIsDisplayed()
        rule.onNodeWithTag("delete_linux_1_cancel").performClick()
        assertEquals(0, deleteCount)

        rule.onNodeWithTag("linux_card_more_1").performClick()
        rule.onNodeWithTag("linux_card_delete_1").performClick()
        rule.onNodeWithTag("delete_linux_1_confirm").performClick()
        assertEquals(1, deleteCount)
    }

    @Test
    fun p0_2_rollbackAndCommitSnapshotRequireConfirmation() {
        var rollbackCount = 0
        var commitCount = 0
        rule.setContent {
            AegisBoxTheme {
                InstanceDetailScreen(
                    cfg = sampleLinux(hasCheckpoint = true),
                    live = null,
                    driverProfiles = emptyList(),
                    daemonConnected = true,
                    busy = false,
                    onBack = {},
                    onSetGpuMode = {},
                    onSetDriverProfile = {},
                    onSetSudoPolicy = {},
                    onCopySudoToken = {},
                    onSetPowerProfile = {},
                    onToggleAutoStart = {},
                    onToggleOciCtl = {},
                    onCreateCheckpoint = {},
                    onRollbackCheckpoint = { rollbackCount++ },
                    onCommitCheckpoint = { commitCount++ },
                    onSendSafFile = {},
                    onTrim = {},
                    onExportBackup = {},
                    onDelete = {},
                )
            }
        }

        rule.onNodeWithTag("detail_rollback_btn").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_rollback_dialog").assertIsDisplayed()
        rule.onNodeWithTag("confirm_rollback_cancel").performClick()
        assertEquals(0, rollbackCount)

        rule.onNodeWithTag("detail_rollback_btn").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_rollback_confirm").performClick()
        assertEquals(1, rollbackCount)

        rule.onNodeWithTag("detail_commit_btn").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_commit_dialog").assertIsDisplayed()
        rule.onNodeWithTag("confirm_commit_cancel").performClick()
        assertEquals(0, commitCount)

        rule.onNodeWithTag("detail_commit_btn").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_commit_confirm").performClick()
        assertEquals(1, commitCount)
    }

    @Test
    fun p0_3_deleteOciContainerRequiresConfirmation() {
        var deleteCount = 0
        rule.setContent {
            AegisBoxTheme {
                OciContainerCard(
                    ct = sampleContainer(),
                    live = null,
                    daemonConnected = true,
                    busy = false,
                    onStart = {},
                    onRestart = {},
                    onStop = {},
                    onShell = {},
                    onLogs = {},
                    onDetails = {},
                    onEdit = {},
                    onTrim = {},
                    onDelete = { deleteCount++ },
                    onOpenPort = {},
                )
            }
        }

        rule.onNodeWithTag("oci_card_more_101").performClick()
        rule.onNodeWithTag("oci_card_delete_101").performClick()
        rule.onNodeWithTag("delete_ct_101_dialog").assertIsDisplayed()
        rule.onNodeWithTag("delete_ct_101_cancel").performClick()
        assertEquals(0, deleteCount)

        rule.onNodeWithTag("oci_card_more_101").performClick()
        rule.onNodeWithTag("oci_card_delete_101").performClick()
        rule.onNodeWithTag("delete_ct_101_confirm").performClick()
        assertEquals(1, deleteCount)
    }

    @Test
    fun p0_3_deleteOciPodImageAndVolumeRequireConfirmation() {
        var podDeleted = 0
        var imageDeleted = 0
        var volumeDeleted = 0
        rule.setContent {
            AegisBoxTheme {
                androidx.compose.foundation.layout.Column {
                    OciPodGroupCard(
                        podId = "pod_demo",
                        podRecord = OciPodRecord("pod_demo", "web-stack", emptyList()),
                        livePod = null,
                        members = emptyList(),
                        liveStatuses = emptyMap(),
                        daemonConnected = true,
                        busy = false,
                        onStartPod = {},
                        onStopPod = {},
                        onDeletePod = { podDeleted++ },
                        onStartContainer = {},
                        onRestartContainer = {},
                        onStopContainer = {},
                        onOpenContainerDetail = {},
                        onEditContainer = {},
                        onTrimContainer = {},
                        onViewLogs = {},
                        onShell = {},
                        onDeleteContainer = {},
                        onOpenPort = {},
                    )
                    OciImageCard(
                        image = sampleImage("img1", "nginx:alpine"),
                        referencingCount = 1,
                        daemonConnected = true,
                        busy = false,
                        onRun = {},
                        onDelete = { imageDeleted++ },
                    )
                    OciVolumeCard(
                        volume = OciVolumeConfig("pgdata", 4),
                        referencingNames = emptyList(),
                        busy = false,
                        onDelete = { volumeDeleted++ },
                    )
                }
            }
        }

        rule.onNodeWithTag("pod_delete_pod_demo").performClick()
        rule.onNodeWithTag("delete_pod_pod_demo_cancel").performClick()
        assertEquals(0, podDeleted)
        rule.onNodeWithTag("pod_delete_pod_demo").performClick()
        rule.onNodeWithTag("delete_pod_pod_demo_confirm").performClick()
        assertEquals(1, podDeleted)

        rule.onNodeWithTag("image_delete_img1").performClick()
        rule.onNodeWithTag("delete_image_img1_cancel").performClick()
        assertEquals(0, imageDeleted)
        rule.onNodeWithTag("image_delete_img1").performClick()
        rule.onNodeWithTag("delete_image_img1_confirm").performClick()
        assertEquals(1, imageDeleted)

        rule.onNodeWithTag("volume_delete_pgdata").performClick()
        rule.onNodeWithTag("delete_volume_pgdata_cancel").performClick()
        assertEquals(0, volumeDeleted)
        rule.onNodeWithTag("volume_delete_pgdata").performClick()
        rule.onNodeWithTag("delete_volume_pgdata_confirm").performClick()
        assertEquals(1, volumeDeleted)
    }

    @Test
    fun p0_4_recreateOciRootfsRequiresConfirmation() {
        var recreateCount = 0
        val targetImg = sampleImage("img2", "nginx:1.27-alpine")
        rule.setContent {
            AegisBoxTheme {
                OciContainerFormScreen(
                    image = null,
                    existing = sampleContainer(),
                    existingSecrets = emptyMap(),
                    secretsLoadError = null,
                    volumes = emptyList(),
                    allImages = listOf(targetImg),
                    daemonConnected = true,
                    onBack = {},
                    onCreateAndRun = {},
                    onSaveEdit = { _, _, _ -> },
                    onRecreateRootfs = { _, _, _ -> recreateCount++ },
                )
            }
        }

        rule.onNodeWithTag("oci_recreate_img_img2").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_recreate_img2_dialog").assertIsDisplayed()
        rule.onNodeWithTag("confirm_recreate_img2_cancel").performClick()
        assertEquals(0, recreateCount)

        rule.onNodeWithTag("oci_recreate_img_img2").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_recreate_img2_confirm").performClick()
        assertEquals(1, recreateCount)
    }

    @Test
    fun p0_5_removeDriverRequiresConfirmation() {
        var driverRemoved = 0
        rule.setContent {
            AegisBoxTheme {
                GraphicsDriversSettingsScreen(
                    state = AegisUiState(driverProfiles = listOf("turnip_v25")),
                    onBack = {},
                    onImportDriver = {},
                    onDeleteDriver = { driverRemoved++ },
                )
            }
        }

        rule.onNodeWithTag("driver_remove_turnip_v25").performScrollTo().performClick()
        rule.onNodeWithTag("delete_driver_turnip_v25_dialog").assertIsDisplayed()
        rule.onNodeWithTag("delete_driver_turnip_v25_cancel").performClick()
        assertEquals(0, driverRemoved)

        rule.onNodeWithTag("driver_remove_turnip_v25").performScrollTo().performClick()
        rule.onNodeWithTag("delete_driver_turnip_v25_confirm").performClick()
        assertEquals(1, driverRemoved)
    }

    @Test
    fun p0_6_tracelessUninstallRequiresConfirmation() {
        var uninstallTriggered = 0
        rule.setContent {
            AegisBoxTheme {
                SettingsTab(
                    state = AegisUiState(driverProfiles = listOf("turnip_v25")),
                    onTracelessUninstall = { uninstallTriggered++ },
                )
            }
        }

        rule.onNodeWithTag("settings_uninstall_btn").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_uninstall_dialog").assertIsDisplayed()
        rule.onNodeWithTag("confirm_uninstall_cancel").performClick()
        assertEquals(0, uninstallTriggered)

        rule.onNodeWithTag("settings_uninstall_btn").performScrollTo().performClick()
        rule.onNodeWithTag("confirm_uninstall_confirm").performClick()
        assertEquals(1, uninstallTriggered)
    }

    @Test
    fun lanWarningCheckboxBlocksComposeDeployUntilChecked() {
        var deployCount = 0
        val lanYaml = """
            name: lan-web
            services:
              web:
                image: nginx:alpine
                ports:
                  - "0.0.0.0:18080:80"
        """.trimIndent()
        rule.setContent {
            AegisBoxTheme {
                ComposeEditorScreen(
                    initialYaml = lanYaml,
                    daemonConnected = true,
                    deployInProgress = false,
                    onBack = {},
                    onReadYamlUri = { _, _ -> },
                    onDeploy = { deployCount++ },
                    onCancelDeploy = {},
                )
            }
        }

        rule.onNodeWithTag("compose_deploy_btn").assertIsNotEnabled()
        rule.onNodeWithTag("compose_lan_checkbox").performScrollTo().performClick()
        rule.onNodeWithTag("compose_deploy_btn").assertIsEnabled().performClick()
        assertEquals(1, deployCount)
    }

    @Test
    fun lanWarningCheckboxBlocksOciContainerFormUntilChecked() {
        var createCount = 0
        rule.setContent {
            AegisBoxTheme {
                OciContainerFormScreen(
                    image = sampleImage(),
                    existing = null,
                    existingSecrets = emptyMap(),
                    secretsLoadError = null,
                    volumes = emptyList(),
                    allImages = emptyList(),
                    daemonConnected = true,
                    onBack = {},
                    onCreateAndRun = { createCount++ },
                    onSaveEdit = { _, _, _ -> },
                    onRecreateRootfs = { _, _, _ -> },
                )
            }
        }

        // Initially 127.0.0.1 loopback -> enabled
        rule.onNodeWithTag("oci_form_submit_primary").assertIsEnabled()

        // Toggle port 0 to 0.0.0.0 LAN -> primary submit must be blocked until acknowledged
        rule.onNodeWithTag("oci_form_port_lan_0").performScrollTo().performClick()
        rule.onNodeWithTag("oci_form_submit_primary").assertIsNotEnabled()

        rule.onNodeWithTag("oci_form_lan_checkbox").performScrollTo().performClick()
        rule.onNodeWithTag("oci_form_submit_primary").assertIsEnabled().performClick()
        assertEquals(1, createCount)
    }

    @Test
    fun createVolumeDialogBlocksInvalidNamesAndAcceptsValidNames() {
        var createdName: String? = null
        rule.setContent {
            AegisBoxTheme {
                CreateVolumeDialog(
                    onDismiss = {},
                    onCreate = { name, _ -> createdName = name },
                )
            }
        }

        // Default "data_vol" is valid
        rule.onNodeWithTag("create_volume_confirm_btn").assertIsEnabled()

        // Invalid path traversal name disables confirm and shows inline error
        rule.onNodeWithTag("create_volume_name_input").performTextReplacement("../evil")
        rule.onNodeWithTag("create_volume_confirm_btn").assertIsNotEnabled()
        rule.onNodeWithTag("create_volume_name_error").assertIsDisplayed()

        // Valid name re-enables confirm and submits trimmed value
        rule.onNodeWithTag("create_volume_name_input").performTextReplacement("pg_data-1.vol")
        rule.onNodeWithTag("create_volume_confirm_btn").assertIsEnabled().performClick()
        assertEquals("pg_data-1.vol", createdName)
    }

    @Test
    fun frozenLinuxInstanceDisablesExchangeExportAndHidesCardMenuExchangeItems() {
        val frozenLive = LiveInstanceStatus(
            id = 1,
            name = "ubuntu-dev",
            state = "Frozen",
            laneAUid = 8001,
            securityTier = "L3LandlockV6",
            leaderPid = 1001,
            taskCount = 2,
            memoryBytes = 32L * 1024 * 1024,
        )
        rule.setContent {
            AegisBoxTheme {
                LinuxInstanceCard(
                    cfg = sampleLinux(),
                    live = frozenLive,
                    daemonConnected = true,
                    busy = false,
                    onStart = {},
                    onStop = {},
                    onDesktop = {},
                    onTerminal = {},
                    onOpenDetails = {},
                    onSendFile = {},
                    onToggleFreeze = {},
                    onDelete = {},
                )
            }
        }
        rule.onNodeWithTag("linux_card_more_1").performClick()
        rule.onNodeWithTag("linux_card_export_file_1").assertDoesNotExist()
    }
}
