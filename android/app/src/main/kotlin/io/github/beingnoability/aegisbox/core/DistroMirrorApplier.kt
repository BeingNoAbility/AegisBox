package io.github.beingnoability.aegisbox.core

/**
 * Generates and executes atomic, injection-safe in-guest package mirror configuration scripts
 * over Lane B `ExecCommand` (zero `aegisd` protocol changes; keeps `DAEMON_PROTOCOL_REV = 4`).
 *
 * Security & Hygiene Invariants:
 * - Never touches third-party `.list` / `.sources` files under `/etc/apt/sources.list.d/`.
 * - Losslessly comments out ONLY official default Ubuntu/Debian lines in `/etc/apt/sources.list`.
 * - Preserves Alpine's current branch (`v3.21`/`edge`) and any user-added custom repository lines,
 *   and NEVER manually creates `/etc/ssl/cert.pem` (Alpine 3.21 ships `ca-certificates-bundle`).
 * - Dynamically reads `VERSION_CODENAME` from `/etc/os-release` (sanitized `^[a-z0-9-]+$`) so
 *   in-place distro upgrades are never silently downgraded.
 * - Uses single-quoted heredocs (`<<'AEGIS_MIRROR_EOF'`) + `tmp -> chmod 0644 -> chown 0:0 -> mv -f`.
 */
object DistroMirrorApplier {
    private const val MARKER_PREFIX = "# aegis-mirror-key: "

    fun computeMirrorKey(
        distroId: String,
        arch: String,
        effectiveMirrorId: String,
        customUrl: String,
    ): String {
        val normCustom = if (effectiveMirrorId == DistroMirrorCatalog.ID_CUSTOM) {
            DistroMirrorCatalog.normalizeAndValidateCustomUrl(customUrl).getOrDefault("")
        } else {
            ""
        }
        return "$distroId|$arch|$effectiveMirrorId|$normCustom"
    }

    /**
     * Build a pure POSIX `/bin/sh` script that atomically rewrites the first-party package manager's
     * official repository config for `(distroId, arch)`. Returns `null` for unsupported/custom rootfs
     * or invalid custom URLs.
     */
    fun buildApplyScript(
        distroId: String,
        arch: String,
        effectiveMirrorId: String,
        customUrl: String = "",
    ): String? {
        val key = computeMirrorKey(distroId, arch, effectiveMirrorId, customUrl)
        val isCustom = effectiveMirrorId == DistroMirrorCatalog.ID_CUSTOM
        val validCustom = if (isCustom) {
            DistroMirrorCatalog.normalizeAndValidateCustomUrl(customUrl).getOrNull() ?: return null
        } else {
            ""
        }
        val preset = if (isCustom) null else DistroMirrorCatalog.presetById(effectiveMirrorId) ?: return null
        val pkgBase = if (isCustom) validCustom else (preset?.packageBaseUrl(distroId, arch) ?: return null)

        return when (distroId) {
            DistroMirrorCatalog.DISTRO_ALPINE -> buildAlpineScript(pkgBase, key)
            DistroMirrorCatalog.DISTRO_UBUNTU -> {
                val secBase = if (isCustom) validCustom else (preset?.effectiveUbuntuSecurityBase(arch) ?: pkgBase)
                buildUbuntuDeb822Script(pkgBase, secBase, key)
            }
            DistroMirrorCatalog.DISTRO_DEBIAN_13 -> {
                val secBase = if (isCustom) {
                    DistroMirrorCatalog.OFFICIAL_DEBIAN_SECURITY_BASE
                } else {
                    preset?.effectiveDebianSecurityBase() ?: DistroMirrorCatalog.OFFICIAL_DEBIAN_SECURITY_BASE
                }
                buildDebianDeb822Script(pkgBase, secBase, defaultSuite = "trixie", key = key)
            }
            DistroMirrorCatalog.DISTRO_DEBIAN_12 -> {
                val secBase = if (isCustom) {
                    DistroMirrorCatalog.OFFICIAL_DEBIAN_SECURITY_BASE
                } else {
                    preset?.effectiveDebianSecurityBase() ?: DistroMirrorCatalog.OFFICIAL_DEBIAN_SECURITY_BASE
                }
                buildDebianDeb822Script(pkgBase, secBase, defaultSuite = "bookworm", key = key)
            }
            DistroMirrorCatalog.DISTRO_ARCH -> buildArchMirrorlistScript(
                baseUrl = pkgBase,
                arch = arch,
                includeOfficialFallback = effectiveMirrorId != DistroMirrorCatalog.ID_OFFICIAL,
                key = key,
            )
            else -> null
        }
    }

    private fun buildAlpineScript(alpineBase: String, key: String): String {
        val cleanBase = alpineBase.trimEnd('/')
        return buildString {
            appendLine("set -e")
            appendLine("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            appendLine("[ -d /etc/apk ] || exit 0")
            appendLine("BASE_URL=\$(cat <<'AEGIS_MIRROR_EOF'")
            appendLine(cleanBase)
            appendLine("AEGIS_MIRROR_EOF")
            appendLine(")")
            appendLine("MIRROR_KEY=\$(cat <<'AEGIS_MIRROR_EOF'")
            appendLine(key)
            appendLine("AEGIS_MIRROR_EOF")
            appendLine(")")
            appendLine("BRANCH=\"\"")
            appendLine("if [ -f /etc/apk/repositories ]; then")
            appendLine("  BRANCH=\$(sed -nE 's|^#*[[:space:]]*https?://[^/]+.*/(v[0-9]+\\.[0-9]+|edge)/(main|community)[[:space:]]*$|\\1|p' /etc/apk/repositories | head -n 1 || true)")
            appendLine("fi")
            appendLine("if [ -z \"\$BRANCH\" ] && [ -f /etc/os-release ]; then")
            appendLine("  VER=\$(sed -nE 's/^VERSION_ID=\"?([0-9]+\\.[0-9]+).*/v\\1/p' /etc/os-release | head -n 1 || true)")
            appendLine("  [ -n \"\$VER\" ] && BRANCH=\"\$VER\"")
            appendLine("fi")
            appendLine("case \"\$BRANCH\" in v[0-9]*.[0-9]*|edge) ;; *) BRANCH=\"v3.21\" ;; esac")
            appendLine("TMP=\"/etc/apk/repositories.aegis.tmp.\$\$\"")
            appendLine("{")
            appendLine("  printf '%s%s\\n' '$MARKER_PREFIX' \"\$MIRROR_KEY\"")
            appendLine("  printf '%s/%s/main\\n' \"\$BASE_URL\" \"\$BRANCH\"")
            appendLine("  printf '%s/%s/community\\n' \"\$BASE_URL\" \"\$BRANCH\"")
            appendLine("  if [ -f /etc/apk/repositories ]; then")
            appendLine("    grep -vE '^# aegis-mirror-key:|^#*[[:space:]]*https?://[^[:space:]]+/(v[0-9]+\\.[0-9]+|edge)/(main|community)[[:space:]]*$|^$' /etc/apk/repositories || true")
            appendLine("  fi")
            appendLine("} > \"\$TMP\"")
            appendLine("chmod 0644 \"\$TMP\"")
            appendLine("chown 0:0 \"\$TMP\" 2>/dev/null || true")
            appendLine("mv -f \"\$TMP\" /etc/apk/repositories")
            appendLine("echo 'AEGIS_MIRROR_APPLIED'")
        }.trimEnd()
    }

    private fun buildUbuntuDeb822Script(mainBase: String, securityBase: String, key: String): String {
        val cleanMain = mainBase.trimEnd('/')
        val cleanSec = securityBase.trimEnd('/')
        val stanzas = if (cleanMain == cleanSec) {
            buildString {
                appendLine("Types: deb")
                appendLine("URIs: $cleanMain")
                appendLine("Suites: __SUITE__ __SUITE__-updates __SUITE__-backports __SUITE__-security")
                appendLine("Components: main restricted universe multiverse")
                append("__SIGNED_BY__")
            }
        } else {
            buildString {
                appendLine("Types: deb")
                appendLine("URIs: $cleanMain")
                appendLine("Suites: __SUITE__ __SUITE__-updates __SUITE__-backports")
                appendLine("Components: main restricted universe multiverse")
                appendLine("__SIGNED_BY__")
                appendLine()
                appendLine("Types: deb")
                appendLine("URIs: $cleanSec")
                appendLine("Suites: __SUITE__-security")
                appendLine("Components: main restricted universe multiverse")
                append("__SIGNED_BY__")
            }
        }
        return buildAptDeb822Script(
            targetFile = "/etc/apt/sources.list.d/ubuntu.sources",
            keyringPath = "/usr/share/keyrings/ubuntu-archive-keyring.gpg",
            defaultSuite = "noble",
            officialLegacyRegex = "(archive\\.ubuntu\\.com|ports\\.ubuntu\\.com|security\\.ubuntu\\.com)",
            stanzasTemplate = stanzas,
            key = key,
        )
    }

    private fun buildDebianDeb822Script(
        mainBase: String,
        securityBase: String,
        defaultSuite: String,
        key: String,
    ): String {
        val cleanMain = mainBase.trimEnd('/')
        val cleanSec = securityBase.trimEnd('/')
        val stanzas = buildString {
            appendLine("Types: deb")
            appendLine("URIs: $cleanMain")
            appendLine("Suites: __SUITE__ __SUITE__-updates")
            appendLine("Components: main contrib non-free non-free-firmware")
            appendLine("__SIGNED_BY__")
            appendLine()
            appendLine("Types: deb")
            appendLine("URIs: $cleanSec")
            appendLine("Suites: __SUITE__-security")
            appendLine("Components: main contrib non-free non-free-firmware")
            append("__SIGNED_BY__")
        }
        return buildAptDeb822Script(
            targetFile = "/etc/apt/sources.list.d/debian.sources",
            keyringPath = "/usr/share/keyrings/debian-archive-keyring.gpg",
            defaultSuite = defaultSuite,
            officialLegacyRegex = "(deb\\.debian\\.org|security\\.debian\\.org|ftp\\.[a-z0-9.-]+\\.debian\\.org)",
            stanzasTemplate = stanzas,
            key = key,
        )
    }

    private fun buildAptDeb822Script(
        targetFile: String,
        keyringPath: String,
        defaultSuite: String,
        officialLegacyRegex: String,
        stanzasTemplate: String,
        key: String,
    ): String = buildString {
        appendLine("set -e")
        appendLine("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        appendLine("[ -d /etc/apt ] || exit 0")
        appendLine("mkdir -p /etc/apt/sources.list.d")
        appendLine("SUITE=\"\"")
        appendLine("if [ -f /etc/os-release ]; then")
        appendLine("  SUITE=\$(sed -nE 's/^VERSION_CODENAME=\"?([a-z0-9-]+)\"?.*$/\\1/p' /etc/os-release | head -n 1 || true)")
        appendLine("fi")
        appendLine("case \"\$SUITE\" in ''|*[!a-z0-9-]*) SUITE=\"$defaultSuite\" ;; esac")
        appendLine("TMP=\"${targetFile}.aegis.tmp.\$\$\"")
        appendLine("if [ -f \"$keyringPath\" ]; then")
        appendLine("  sed -e \"s|__SUITE__|\$SUITE|g\" -e \"s|__SIGNED_BY__|Signed-By: $keyringPath|g\" <<'AEGIS_MIRROR_EOF' > \"\$TMP\"")
        appendLine("$MARKER_PREFIX$key")
        appendLine(stanzasTemplate)
        appendLine("AEGIS_MIRROR_EOF")
        appendLine("else")
        appendLine("  sed -e \"s|__SUITE__|\$SUITE|g\" -e '/^__SIGNED_BY__$/d' <<'AEGIS_MIRROR_EOF' > \"\$TMP\"")
        appendLine("$MARKER_PREFIX$key")
        appendLine(stanzasTemplate)
        appendLine("AEGIS_MIRROR_EOF")
        appendLine("fi")
        appendLine("chmod 0644 \"\$TMP\"")
        appendLine("chown 0:0 \"\$TMP\" 2>/dev/null || true")
        appendLine("mv -f \"\$TMP\" \"$targetFile\"")
        appendLine("if [ -f /etc/apt/sources.list ]; then")
        appendLine("  SL_TMP=\"/etc/apt/sources.list.aegis.tmp.\$\$\"")
        appendLine("  sed -E \"/^[[:space:]]*deb(-src)?[[:space:]].*$officialLegacyRegex/ s/^/# aegisbox-managed: /\" /etc/apt/sources.list > \"\$SL_TMP\"")
        appendLine("  chmod 0644 \"\$SL_TMP\"")
        appendLine("  chown 0:0 \"\$SL_TMP\" 2>/dev/null || true")
        appendLine("  mv -f \"\$SL_TMP\" /etc/apt/sources.list")
        appendLine("fi")
        appendLine("echo 'AEGIS_MIRROR_APPLIED'")
    }.trimEnd()

    private fun buildArchMirrorlistScript(
        baseUrl: String,
        arch: String,
        includeOfficialFallback: Boolean,
        key: String,
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        val primaryLine = if (arch == "aarch64") {
            "Server = $cleanBase/\$arch/\$repo"
        } else {
            "Server = $cleanBase/\$repo/os/\$arch"
        }
        val fallbackLine = if (!includeOfficialFallback) {
            null
        } else if (arch == "aarch64") {
            "Server = ${DistroMirrorCatalog.OFFICIAL_ARCH_ARM_BASE}/\$arch/\$repo"
        } else {
            "Server = ${DistroMirrorCatalog.OFFICIAL_ARCH_X64_BASE}/\$repo/os/\$arch"
        }
        return buildString {
            appendLine("set -e")
            appendLine("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            appendLine("[ -d /etc/pacman.d ] || exit 0")
            appendLine("TMP=\"/etc/pacman.d/mirrorlist.aegis.tmp.\$\$\"")
            appendLine("cat <<'AEGIS_MIRROR_EOF' > \"\$TMP\"")
            appendLine("$MARKER_PREFIX$key")
            appendLine(primaryLine)
            if (fallbackLine != null) appendLine(fallbackLine)
            appendLine("AEGIS_MIRROR_EOF")
            appendLine("chmod 0644 \"\$TMP\"")
            appendLine("chown 0:0 \"\$TMP\" 2>/dev/null || true")
            appendLine("mv -f \"\$TMP\" /etc/pacman.d/mirrorlist")
            appendLine("echo 'AEGIS_MIRROR_APPLIED'")
        }.trimEnd()
    }

    /**
     * Synchronize the running container's in-guest package manager mirror with its configured
     * selection if `appliedMirrorKey` is out of date. Non-throwing & idempotent.
     */
    fun syncInstanceMirrorIfNeeded(
        daemon: DaemonGateway,
        vault: VaultStore,
        cfg: InstanceConfig,
    ): Boolean {
        if (!daemon.isConnected) return false
        val distroId = DistroMirrorCatalog.resolveDistroId(cfg.distroId, cfg.distro) ?: return false
        val arch = vault.deviceArch()
        val globalDefault = vault.getVaultSettings().defaultDistroMirrorId
        val resolved = DistroMirrorCatalog.resolveEffectiveMirror(
            distroId = distroId,
            arch = arch,
            instanceMirrorId = cfg.packageMirrorId,
            customMirrorUrl = cfg.customMirrorUrl,
            globalDefaultId = globalDefault,
        )
        val targetKey = computeMirrorKey(distroId, arch, resolved.effectiveMirrorId, resolved.customUrl)
        if (cfg.appliedMirrorKey == targetKey) return true
        val script = buildApplyScript(distroId, arch, resolved.effectiveMirrorId, resolved.customUrl) ?: return false
        return runCatching {
            val res = daemon.execCommand(
                id = cfg.id,
                laneB = true,
                argv = listOf("/bin/sh", "-c", script),
            )
            if (res.exitCode == 0 && res.stdout.contains("AEGIS_MIRROR_APPLIED")) {
                vault.updateInstanceAppliedMirrorKey(cfg.id, targetKey)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }
}
