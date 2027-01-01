package io.github.beingnoability.aegisbox.core

import java.util.Locale

/**
 * Pure, data-driven Desktop Environment (DE) registry, monotonic asymptotic package-manager
 * progress parser, and hardened X11 (`Xlorie`) + path-based D-Bus session scripts across all
 * 5 official distros (Alpine 3.21, Ubuntu 24.04, Debian 12/13, Arch Linux) plus custom tarballs.
 *
 * Security & Reliability Invariants:
 * - Zero Display Managers (`lightdm`/`sddm`/`gdm`) and zero screen lockers (`xfce4-screensaver`,
 *   `light-locker`, `xscreensaver`) because container user `aegis` is passwordless (`shadow:*`).
 * - Disables `xfwm4` compositing on first launch (prevents black screens across Turnip/VirGL/CPU).
 * - Uses RAM `/run/user/$AEGIS_UID/bus` path-based D-Bus inside the desktop's own `setsid()` PGID
 *   (immune to L3/Tier-2 `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET` and atomically reaped on switch).
 * - Includes `ca-certificates`, lightweight CJK fonts, and low-inode icon themes (NEVER Papirus!).
 */
data class DesktopProfileSpec(
    val id: String,
    val approxDownloadMb: Int,
    val minGuestFreeMb: Int,
    val minHostHeadroomMb: Int,
    val approxRamMb: Int,
    val needsDbus: Boolean,
    val minGuestFreeInodes: Long = 10_000L,
)

enum class DesktopInstallStage(val baseProgress: Float) {
    PREPARING(0.08f),
    UPDATING_INDEX(0.20f),
    DOWNLOADING(0.26f),
    INSTALLING(0.68f),
    CONFIGURING(0.86f),
}

data class DesktopInstallProgress(
    val stage: DesktopInstallStage,
    val progress: Float,
    val detailLine: String,
    val pkgCount: Int = 0,
)

data class GuestDesktopProbe(
    val installedProfiles: Set<String>,
    val freeMb: Long,
    val packageManager: String, // "apk" | "apt" | "pacman" | "unknown"
    val freeInodes: Long = 0L,
)

object DesktopProfiles {
    const val ID_OPENBOX = "openbox"
    const val ID_XFCE = "xfce"
    const val ID_LXQT = "lxqt"
    const val DEFAULT_ID = ID_OPENBOX

    val ALL: List<DesktopProfileSpec> = listOf(
        DesktopProfileSpec(
            id = ID_OPENBOX,
            approxDownloadMb = 60,
            minGuestFreeMb = 160,
            minHostHeadroomMb = 256,
            approxRamMb = 50,
            needsDbus = false,
            minGuestFreeInodes = 10_000L,
        ),
        DesktopProfileSpec(
            id = ID_XFCE,
            approxDownloadMb = 400,
            minGuestFreeMb = 800,
            minHostHeadroomMb = 1024,
            approxRamMb = 300,
            needsDbus = true,
            minGuestFreeInodes = 45_000L,
        ),
        DesktopProfileSpec(
            id = ID_LXQT,
            approxDownloadMb = 350,
            minGuestFreeMb = 600,
            minHostHeadroomMb = 768,
            approxRamMb = 200,
            needsDbus = true,
            minGuestFreeInodes = 45_000L,
        ),
    )

    private val BY_ID = ALL.associateBy { it.id }

    fun normalizeId(raw: String?): String {
        val key = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return if (key in BY_ID) key else DEFAULT_ID
    }

    fun specFor(id: String?): DesktopProfileSpec = BY_ID[normalizeId(id)] ?: ALL.first()

    /** Compute touch-friendly X11 DPI from logical desktop resolution. */
    fun recommendedDpiForResolution(width: Int, height: Int): Int = when {
        width >= 1800 || height >= 1000 -> 120
        width >= 1400 || height >= 850 -> 108
        else -> 96
    }

    /** Fast Lane A probe reporting installed profiles, guest `/` free MiB, free inodes, and package manager. */
    fun probeGuestDesktopEnvScript(): String = """
        export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
        inst=""
        has_xkb=0
        if [ -d /usr/share/X11/xkb ] || [ -d /usr/share/xkeyboard-config-2 ]; then has_xkb=1; fi
        if [ "${'$'}has_xkb" -eq 1 ] && command -v openbox >/dev/null 2>&1 && (command -v xterm >/dev/null 2>&1 || command -v xfce4-terminal >/dev/null 2>&1 || command -v qterminal >/dev/null 2>&1); then
          inst="${'$'}{inst}openbox,"
        fi
        if [ "${'$'}has_xkb" -eq 1 ] && command -v startxfce4 >/dev/null 2>&1 && command -v xfwm4 >/dev/null 2>&1 && command -v xfce4-panel >/dev/null 2>&1 && command -v xfdesktop >/dev/null 2>&1 && command -v xfce4-terminal >/dev/null 2>&1 && command -v thunar >/dev/null 2>&1 && command -v dbus-daemon >/dev/null 2>&1; then
          inst="${'$'}{inst}xfce,"
        fi
        if [ "${'$'}has_xkb" -eq 1 ] && command -v startlxqt >/dev/null 2>&1 && command -v lxqt-panel >/dev/null 2>&1 && command -v pcmanfm-qt >/dev/null 2>&1 && command -v qterminal >/dev/null 2>&1 && command -v openbox >/dev/null 2>&1 && command -v dbus-daemon >/dev/null 2>&1; then
          inst="${'$'}{inst}lxqt,"
        fi
        free_mb=${'$'}(df -Pk / 2>/dev/null | awk 'NR==2{print int(${'$'}4/1024)}' || echo 0)
        free_inodes=${'$'}(df -Pi / 2>/dev/null | awk 'NR==2{print ${'$'}4}' || echo 0)
        case "${'$'}free_inodes" in ''|*[!0-9]*) free_inodes=${'$'}(df -i / 2>/dev/null | awk 'NR==2{print ${'$'}4}' || echo 0) ;; esac
        pm="unknown"
        if command -v apk >/dev/null 2>&1; then pm="apk"
        elif command -v apt-get >/dev/null 2>&1; then pm="apt"
        elif command -v pacman >/dev/null 2>&1; then pm="pacman"
        fi
        echo "INSTALLED=${'$'}inst"
        echo "FREE_MB=${'$'}{free_mb:-0}"
        echo "FREE_INODES=${'$'}{free_inodes:-0}"
        echo "PM=${'$'}pm"
    """.trimIndent()

    fun parseGuestProbeOutput(stdout: String): GuestDesktopProbe {
        var installed = emptySet<String>()
        var freeMb = 0L
        var freeInodes = 0L
        var pm = "unknown"
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("INSTALLED=") -> {
                    installed = line.removePrefix("INSTALLED=")
                        .split(',')
                        .map { it.trim() }
                        .filter { it in BY_ID }
                        .toSet()
                }
                line.startsWith("FREE_MB=") -> {
                    freeMb = line.removePrefix("FREE_MB=").trim().toLongOrNull() ?: 0L
                }
                line.startsWith("FREE_INODES=") -> {
                    freeInodes = line.removePrefix("FREE_INODES=").trim().toLongOrNull() ?: 0L
                }
                line.startsWith("PM=") -> {
                    pm = line.removePrefix("PM=").trim().ifBlank { "unknown" }
                }
            }
        }
        return GuestDesktopProbe(installed, freeMb, pm, freeInodes)
    }

    private fun checkExprFor(pid: String): String {
        val xkbCheck = "([ -d /usr/share/X11/xkb ] || [ -d /usr/share/xkeyboard-config-2 ])"
        return when (pid) {
            ID_XFCE -> "command -v startxfce4 >/dev/null 2>&1 && command -v xfwm4 >/dev/null 2>&1 && command -v xfce4-panel >/dev/null 2>&1 && command -v xfdesktop >/dev/null 2>&1 && command -v xfce4-terminal >/dev/null 2>&1 && command -v thunar >/dev/null 2>&1 && command -v dbus-daemon >/dev/null 2>&1 && $xkbCheck"
            ID_LXQT -> "command -v startlxqt >/dev/null 2>&1 && command -v lxqt-panel >/dev/null 2>&1 && command -v pcmanfm-qt >/dev/null 2>&1 && command -v qterminal >/dev/null 2>&1 && command -v openbox >/dev/null 2>&1 && command -v dbus-daemon >/dev/null 2>&1 && $xkbCheck"
            else -> "command -v openbox >/dev/null 2>&1 && (command -v xterm >/dev/null 2>&1 || command -v xfce4-terminal >/dev/null 2>&1 || command -v qterminal >/dev/null 2>&1) && $xkbCheck"
        }
    }

    /** Fast check for whether the chosen profile's required binaries & XKB data exist. */
    fun checkProfileInstalledScript(profileId: String): String {
        val pid = normalizeId(profileId)
        val checkExpr = checkExprFor(pid)
        return """
            export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            $checkExpr
        """.trimIndent()
    }

    /**
     * Multi-distro idempotent Lane B installation script for [profileId] with:
     * - Repo enablement (Alpine `community`, Ubuntu DEB822 `universe`, Deb/Ubu `policy-rc.d`)
     * - Interrupted package-manager recovery (`dpkg --configure -a`, `apk fix`, stale `pacman` `db.lck`)
     * - Non-zero exit `trap` cache cleanup so partial downloads never exhaust space or inodes
     * - `ca-certificates` + lightweight low-inode icon themes (NEVER `papirus-icon-theme`!)
     * - Strictly zero Display Managers (`lightdm`/`sddm`/`gdm`) and zero screen lockers
     */
    fun installProfileScript(
        profileId: String,
        guestLocale: String = DistroLocaleScripts.LOCALE_EN,
    ): String {
        val pid = normalizeId(profileId)
        val apkPkgs = when (pid) {
            ID_XFCE -> "ca-certificates xfce4 xfce4-terminal thunar adwaita-icon-theme dbus pulseaudio xsetroot xset xkeyboard-config font-misc-misc mesa-dri-gallium mesa-gl mesa-gles mesa-egl vulkan-loader libxcb libxshmfence libx11"
            ID_LXQT -> "ca-certificates lxqt-session lxqt-panel lxqt-config lxqt-qtplugin lxqt-runner pcmanfm-qt qterminal openbox tango-icon-theme adwaita-icon-theme dbus pulseaudio xsetroot xset xkeyboard-config font-misc-misc mesa-dri-gallium mesa-gl mesa-gles mesa-egl vulkan-loader libxcb libxshmfence libx11"
            else -> "ca-certificates openbox xterm xsetroot font-misc-misc xkeyboard-config pulseaudio mesa-dri-gallium mesa-gl mesa-gles mesa-egl vulkan-loader libxcb libxshmfence libx11"
        }
        val aptPkgs = when (pid) {
            ID_XFCE -> "ca-certificates xfwm4 xfce4-session xfce4-panel xfdesktop4 xfce4-settings thunar xfce4-appfinder xfce4-terminal adwaita-icon-theme dbus-daemon dbus-x11 pulseaudio x11-xserver-utils xkb-data xfonts-base fonts-dejavu-core fonts-wqy-microhei psmisc libgl1-mesa-dri libglx-mesa0 libegl-mesa0 libvulkan1 libxcb-dri3-0 libxcb-present0 libxcb-sync1 libxcb-shm0 libxcb-randr0 libxcb-xfixes0 libxshmfence1 libx11-xcb1"
            ID_LXQT -> "ca-certificates lxqt-session lxqt-panel lxqt-config lxqt-qtplugin lxqt-runner lxqt-themes lxqt-notificationd lxqt-globalkeys openbox qterminal pcmanfm-qt adwaita-icon-theme dbus-daemon dbus-x11 pulseaudio x11-xserver-utils xkb-data xfonts-base fonts-dejavu-core fonts-wqy-microhei psmisc libgl1-mesa-dri libglx-mesa0 libegl-mesa0 libvulkan1 libxcb-dri3-0 libxcb-present0 libxcb-sync1 libxcb-shm0 libxcb-randr0 libxcb-xfixes0 libxshmfence1 libx11-xcb1"
            else -> "ca-certificates openbox xterm pulseaudio x11-xserver-utils xkb-data xfonts-base fonts-dejavu-core fonts-wqy-microhei psmisc libgl1-mesa-dri libglx-mesa0 libegl-mesa0 libvulkan1 libxcb-dri3-0 libxcb-present0 libxcb-sync1 libxcb-shm0 libxcb-randr0 libxcb-xfixes0 libxshmfence1 libx11-xcb1"
        }
        val pacmanPkgs = when (pid) {
            ID_XFCE -> "xfwm4 xfce4-session xfce4-panel xfdesktop xfce4-settings thunar xfce4-appfinder xfce4-terminal adwaita-icon-theme dbus xorg-xsetroot xorg-xset xorg-xrdb xkeyboard-config ttf-dejavu wqy-microhei psmisc mesa vulkan-icd-loader libxcb libxshmfence"
            ID_LXQT -> "lxqt-session lxqt-panel lxqt-config lxqt-qtplugin lxqt-runner lxqt-themes pcmanfm-qt qterminal openbox breeze-icons qt6-svg dbus xorg-xsetroot xorg-xset xorg-xrdb xkeyboard-config ttf-dejavu wqy-microhei psmisc mesa vulkan-icd-loader libxcb libxshmfence"
            else -> "openbox xterm xorg-xsetroot xkeyboard-config ttf-dejavu wqy-microhei psmisc mesa vulkan-icd-loader libxcb libxshmfence"
        }

        return buildString {
            appendLine("set -e")
            appendLine("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            appendLine("cleanup_on_fail() {")
            appendLine("  rc=\$?")
            appendLine("  if [ \"\$rc\" -ne 0 ]; then")
            appendLine("    if command -v pacman >/dev/null 2>&1; then")
            appendLine("      pacman -Scc --noconfirm >/dev/null 2>&1 || true")
            appendLine("      rm -rf /var/cache/pacman/pkg/* 2>/dev/null || true")
            appendLine("    elif command -v apt-get >/dev/null 2>&1; then")
            appendLine("      rm -rf /var/cache/apt/archives/partial/* 2>/dev/null || true")
            appendLine("      apt-get clean >/dev/null 2>&1 || true")
            appendLine("    elif command -v apk >/dev/null 2>&1; then")
            appendLine("      rm -rf /var/cache/apk/* 2>/dev/null || true")
            appendLine("    fi")
            appendLine("  fi")
            appendLine("  exit \"\$rc\"")
            appendLine("}")
            appendLine("trap cleanup_on_fail EXIT")
            appendLine("echo 'AEGIS_STAGE:PREPARING'")
            appendLine("if command -v apk >/dev/null 2>&1; then")
            appendLine("  if [ -f /etc/apk/repositories ] && ! grep -qE '^[^#].*/community$' /etc/apk/repositories; then")
            appendLine("    if grep -qE '^#.*(/community)$' /etc/apk/repositories; then")
            appendLine("      sed -i 's|^#\\s*\\(.*community\\)$|\\1|' /etc/apk/repositories")
            appendLine("    else")
            appendLine("      main_line=\$(grep -m1 -E '^[^#].*/main$' /etc/apk/repositories || true)")
            appendLine("      [ -n \"\$main_line\" ] && echo \"\${main_line%/main}/community\" >> /etc/apk/repositories")
            appendLine("    fi")
            appendLine("  fi")
            appendLine("  apk fix >/dev/null 2>&1 || true")
            appendLine("  echo 'AEGIS_STAGE:UPDATING_INDEX'")
            appendLine("  apk update")
            appendLine("  echo 'AEGIS_STAGE:INSTALLING'")
            appendLine("  apk_rc=0")
            appendLine("  apk add --no-cache $apkPkgs || apk_rc=\$?")
            appendLine("  if [ \"\$apk_rc\" -ne 0 ]; then")
            appendLine("    if ! apk info -e $apkPkgs >/dev/null 2>&1 || ! (${checkExprFor(pid)}); then exit \"\$apk_rc\"; fi")
            appendLine("  fi")
            appendLine("  apk add --no-cache xrdb 2>/dev/null || true")
            DesktopAudioScripts.alpineBestEffortAlsaLines().forEach(::appendLine)
            appendLine("  apk add --no-cache font-dejavu 2>/dev/null || apk add --no-cache ttf-dejavu 2>/dev/null || true")
            if (pid == ID_LXQT) {
                appendLine("  apk add --no-cache qt6-qtsvg 2>/dev/null || apk add --no-cache qt5-qtsvg 2>/dev/null || true")
                appendLine("  apk add --no-cache lxqt-themes 2>/dev/null || true")
            }
            if (pid == ID_OPENBOX) {
                // Keep Openbox lightweight: best-effort font-wqy-zenhei only (never fall back to ~72 MiB font-noto-cjk).
                appendLine("  apk add --no-cache font-wqy-zenhei 2>/dev/null || true")
            } else {
                appendLine("  apk add --no-cache font-wqy-zenhei 2>/dev/null || apk add --no-cache font-noto-cjk 2>/dev/null || true")
            }
            val apkPostLocale = DistroLocaleScripts.alpineDesktopPostLocaleLines(guestLocale, pid, indent = "  ")
            if (apkPostLocale.isNotEmpty()) appendLine(apkPostLocale)
            appendLine("elif command -v apt-get >/dev/null 2>&1; then")
            appendLine("  export DEBIAN_FRONTEND=noninteractive")
            appendLine("  if [ ! -x /usr/sbin/policy-rc.d ]; then")
            appendLine("    mkdir -p /usr/sbin && printf '#!/bin/sh\\nexit 101\\n' > /usr/sbin/policy-rc.d && chmod 755 /usr/sbin/policy-rc.d")
            appendLine("  fi")
            appendLine("  if [ -f /etc/apt/sources.list.d/ubuntu.sources ]; then")
            appendLine("    sed -i '/^Components:/ { /universe/! s/$/ universe/; }' /etc/apt/sources.list.d/ubuntu.sources")
            appendLine("  fi")
            appendLine("  rm -rf /var/cache/apt/archives/partial/* 2>/dev/null || true")
            appendLine("  if ! grep -qxE 'dpkg|apt-get' /proc/[0-9]*/comm 2>/dev/null; then")
            appendLine("    dpkg --configure -a || true")
            appendLine("    apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -f -y || true")
            appendLine("  fi")
            appendLine("  echo 'AEGIS_STAGE:UPDATING_INDEX'")
            appendLine("  apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 update")
            val aptPreLocale = DistroLocaleScripts.aptDesktopPreLocaleLines(guestLocale, pid, indent = "  ", quietInstall = true)
            if (aptPreLocale.isNotEmpty()) appendLine(aptPreLocale)
            appendLine("  echo 'AEGIS_STAGE:DOWNLOADING'")
            appendLine("  apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -y --no-install-recommends $aptPkgs")
            DesktopAudioScripts.aptBestEffortAlsaLines().forEach(::appendLine)
            if (pid == ID_LXQT) {
                appendLine("  for opt_pkg in tango-icon-theme adwaita-icon-theme-legacy; do")
                appendLine("    apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -y --no-install-recommends \"\$opt_pkg\" 2>/dev/null || true")
                appendLine("  done")
                appendLine("  if ldd \"\$(command -v lxqt-panel)\" 2>/dev/null | grep -qi libQt6; then")
                appendLine("    for opt_pkg in qt6-svg-plugins libqt6svg6; do")
                appendLine("      apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -y --no-install-recommends \"\$opt_pkg\" 2>/dev/null || true")
                appendLine("    done")
                appendLine("  else")
                appendLine("    apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -y --no-install-recommends libqt5svg5 2>/dev/null || true")
                appendLine("  fi")
            }
            appendLine("  echo 'AEGIS_STAGE:CONFIGURING'")
            appendLine("  apt-get clean && rm -rf /var/lib/apt/lists/*")
            appendLine("elif command -v pacman >/dev/null 2>&1; then")
            appendLine("  [ -d /etc/pacman.d/gnupg ] || (pacman-key --init && pacman-key --populate)")
            appendLine("  if [ -f /var/lib/pacman/db.lck ] && ! grep -qx 'pacman' /proc/[0-9]*/comm 2>/dev/null; then")
            appendLine("    rm -f /var/lib/pacman/db.lck")
            appendLine("  fi")
            appendLine("  echo 'AEGIS_STAGE:UPDATING_INDEX'")
            appendLine("  pacman -Syu --noconfirm")
            val archPreLocale = DistroLocaleScripts.archDesktopPreLocaleLines(guestLocale, indent = "  ")
            if (archPreLocale.isNotEmpty()) appendLine(archPreLocale)
            appendLine("  echo 'AEGIS_STAGE:DOWNLOADING'")
            DesktopAudioScripts.archInstallWithAudioLines(pacmanPkgs).forEach(::appendLine)
            appendLine("  echo 'AEGIS_STAGE:CONFIGURING'")
            appendLine("  command -v locale-gen >/dev/null 2>&1 && locale-gen >/dev/null 2>&1 || true")
            appendLine("  rm -rf /var/cache/pacman/pkg/*")
            appendLine("else")
            appendLine("  echo 'UNSUPPORTED_PACKAGE_MANAGER' >&2")
            appendLine("  exit 2")
            appendLine("fi")
            appendLine("echo 'AEGIS_STAGE:CONFIGURING'")
            appendLine("if command -v dbus-uuidgen >/dev/null 2>&1; then")
            appendLine("  if [ ! -s /etc/machine-id ] || grep -qx '00000000000000000000000000000000' /etc/machine-id 2>/dev/null; then")
            appendLine("    dbus-uuidgen > /etc/machine-id 2>/dev/null || true")
            appendLine("  fi")
            appendLine("  if [ -d /var/lib/dbus ] && [ -s /etc/machine-id ]; then")
            appendLine("    cp -f /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null || true")
            appendLine("  fi")
            appendLine("fi")
            appendLine("echo 'AEGIS_DESKTOP_INSTALL_OK:$pid'")
        }
    }

    /**
     * Launch the chosen desktop session inside Lane A against headless Xlorie `:0`.
     * - Terminates ONLY the previous desktop PGID (`$XDG_RUNTIME_DIR/aegis-de.pgid`) cleanly.
     * - Starts a path-based D-Bus daemon (`unix:path=$XDG_RUNTIME_DIR/bus`) inside the SAME
     *   `setsid()` session PGID so switching desktops atomically reaps DE + `dbus-daemon`.
     * - Disables X11 screen blanking/DPMS and `xfwm4` compositing to prevent lockouts/black screens.
     * - Pre-populates clean LXQt `lxqt.conf` (detected icon theme) & `panel.conf` (quicklaunch apps).
     */
    fun startDesktopSessionScript(profileId: String, dpi: Int = 96, cursorSize: Int = 24): String {
        val pid = normalizeId(profileId)
        val safeDpi = dpi.coerceIn(72, 240)
        val safeCursor = cursorSize.coerceIn(16, 64)
        return buildString {
            appendLine("export PATH=/usr/local/bin:/usr/bin:/bin")
            appendLine("export DISPLAY=:0")
            appendLine("export HOME=/home/aegis")
            appendLine("export XCURSOR_SIZE=$safeCursor")
            appendLine("if [ -z \"\$XDG_RUNTIME_DIR\" ]; then")
            appendLine("  export XDG_RUNTIME_DIR=\"/run/user/\$(id -u)\"")
            appendLine("fi")
            appendLine("mkdir -p \"\$XDG_RUNTIME_DIR\" 2>/dev/null || true")
            appendLine("chmod 700 \"\$XDG_RUNTIME_DIR\" 2>/dev/null || true")
            appendLine("export BUS_SOCK=\"\$XDG_RUNTIME_DIR/bus\"")
            appendLine("export DBUS_SESSION_BUS_ADDRESS=\"unix:path=\$BUS_SOCK\"")
            appendLine("export GDK_BACKEND=x11")
            appendLine("export QT_QPA_PLATFORM=xcb")
            appendLine("if [ -z \"\$LD_PRELOAD\" ] && [ -n \"\$AEGIS_SYSVSHM_SHIM\" ] && [ -f /run/aegis/bin/libaegis-sysvshm.so ]; then")
            appendLine("  export LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so")
            appendLine("fi")
            appendLine("PGID_FILE=\"\$XDG_RUNTIME_DIR/aegis-de.pgid\"")
            appendLine("if [ -f \"\$PGID_FILE\" ]; then")
            appendLine("  old_pgid=\$(cat \"\$PGID_FILE\" 2>/dev/null || true)")
            appendLine("  if [ -n \"\$old_pgid\" ] && [ \"\$old_pgid\" -gt 1 ] 2>/dev/null; then")
            appendLine("    kill -TERM -\"\$old_pgid\" 2>/dev/null || kill -TERM \"\$old_pgid\" 2>/dev/null || true")
            appendLine("    for _k in 1 2 3 4 5 6; do")
            appendLine("      kill -0 -\"\$old_pgid\" 2>/dev/null || break")
            appendLine("      sleep 0.2")
            appendLine("    done")
            appendLine("    kill -KILL -\"\$old_pgid\" 2>/dev/null || kill -KILL \"\$old_pgid\" 2>/dev/null || true")
            appendLine("  fi")
            appendLine("  rm -rf \"\$PGID_FILE\" \"\$BUS_SOCK\" \"\$XDG_RUNTIME_DIR/pulse\"")
            appendLine("else")
            appendLine("  killall openbox xfwm4 xfce4-session lxqt-session 2>/dev/null || true")
            appendLine("fi")
            appendLine("ready=0")
            appendLine("for _i in 1 2 3 4 5 6 7 8 9 10 11 12; do")
            appendLine("  if [ -S /tmp/.X11-unix/X0 ]; then")
            appendLine("    ready=1")
            appendLine("    break")
            appendLine("  fi")
            appendLine("  sleep 0.25")
            appendLine("done")
            appendLine("if [ \"\$ready\" -ne 1 ]; then")
            appendLine("  echo \"Xlorie :0 display socket not ready\"")
            appendLine("  exit 1")
            appendLine("fi")
            appendLine("command -v xsetroot >/dev/null 2>&1 && xsetroot -solid \"#1A1D21\" 2>/dev/null || true")
            appendLine("command -v xset >/dev/null 2>&1 && xset s off -dpms 2>/dev/null || true")
            appendLine("if command -v xrdb >/dev/null 2>&1; then")
            appendLine("  [ -f \"\$HOME/.Xresources\" ] && xrdb -merge \"\$HOME/.Xresources\" 2>/dev/null || true")
            if (safeDpi == 96) {
                appendLine("  xrdb -query 2>/dev/null | grep -qi '^Xft\\.dpi:' || printf 'Xft.dpi: 96\\n' | xrdb -merge 2>/dev/null || true")
            } else {
                appendLine("  printf 'Xft.dpi: $safeDpi\\n' | xrdb -merge 2>/dev/null || true")
            }
            if (safeCursor == 24) {
                appendLine("  xrdb -query 2>/dev/null | grep -qi '^Xcursor\\.size:' || printf 'Xcursor.size: 24\\n' | xrdb -merge 2>/dev/null || true")
            } else {
                appendLine("  printf 'Xcursor.size: $safeCursor\\n' | xrdb -merge 2>/dev/null || true")
            }
            appendLine("fi")

            when (pid) {
                ID_XFCE -> {
                    appendLine("mkdir -p \"\$HOME/.config/xfce4/xfconf/xfce-perchannel-xml\" \"\$HOME/.config/autostart\"")
                    appendLine("if [ ! -f \"\$HOME/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml\" ]; then")
                    appendLine("cat > \"\$HOME/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml\" <<'XMLEOF'")
                    appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    appendLine("<channel name=\"xfwm4\" version=\"1.0\">")
                    appendLine("  <property name=\"general\" type=\"empty\">")
                    appendLine("    <property name=\"use_compositing\" type=\"bool\" value=\"false\"/>")
                    appendLine("  </property>")
                    appendLine("</channel>")
                    appendLine("XMLEOF")
                    appendLine("fi")
                    appendLine("for lck in xfce4-screensaver light-locker xscreensaver xfce4-power-manager; do")
                    appendLine("  printf '[Desktop Entry]\\nHidden=true\\n' > \"\$HOME/.config/autostart/\$lck.desktop\"")
                    appendLine("done")
                }
                ID_LXQT -> {
                    appendLine("mkdir -p \"\$HOME/.config/lxqt\"")
                    appendLine("if [ ! -f \"\$HOME/.config/lxqt/session.conf\" ]; then")
                    appendLine("  printf '[General]\\nwindow_manager=openbox\\n' > \"\$HOME/.config/lxqt/session.conf\"")
                    appendLine("fi")
                    appendLine("if [ ! -f \"\$HOME/.config/lxqt/lxqt.conf\" ]; then")
                    appendLine("  icon_theme=\"\"")
                    appendLine("  for cand in breeze Tango Adwaita; do")
                    appendLine("    if [ -f \"/usr/share/icons/\$cand/index.theme\" ]; then icon_theme=\"\$cand\"; break; fi")
                    appendLine("  done")
                    appendLine("  [ -n \"\$icon_theme\" ] && printf '[General]\\nicon_theme=%s\\n' \"\$icon_theme\" > \"\$HOME/.config/lxqt/lxqt.conf\"")
                    appendLine("fi")
                    appendLine("if [ ! -f \"\$HOME/.config/lxqt/panel.conf\" ]; then")
                    appendLine("  term_dt=\"\"; fm_dt=\"\"")
                    appendLine("  for d in /usr/share/applications/qterminal.desktop /usr/share/applications/org.lxqt.QTerminal.desktop; do [ -f \"\$d\" ] && term_dt=\"\$d\" && break; done")
                    appendLine("  for d in /usr/share/applications/pcmanfm-qt.desktop /usr/share/applications/org.lxqt.PCManFM-Qt.desktop; do [ -f \"\$d\" ] && fm_dt=\"\$d\" && break; done")
                    appendLine("  {")
                    appendLine("    printf '[General]\\npanels=panel1\\n\\n[panel1]\\nalignment=Left\\nplugins=mainmenu, quicklaunch, taskbar, tray, statusnotifier, worldclock\\nposition=Bottom\\n\\n[mainmenu]\\ntype=mainmenu\\n\\n[taskbar]\\ntype=taskbar\\n\\n[tray]\\ntype=tray\\n\\n[statusnotifier]\\ntype=statusnotifier\\n\\n[worldclock]\\ntype=worldclock\\n\\n[quicklaunch]\\n'")
                    appendLine("    idx=0")
                    appendLine("    if [ -n \"\$term_dt\" ]; then idx=\$((idx+1)); printf 'apps\\\\%d\\\\desktop=%s\\n' \"\$idx\" \"\$term_dt\"; fi")
                    appendLine("    if [ -n \"\$fm_dt\" ]; then idx=\$((idx+1)); printf 'apps\\\\%d\\\\desktop=%s\\n' \"\$idx\" \"\$fm_dt\"; fi")
                    appendLine("    printf 'apps\\\\size=%d\\ntype=quicklaunch\\n' \"\$idx\"")
                    appendLine("  } > \"\$HOME/.config/lxqt/panel.conf\"")
                    appendLine("fi")
                }
            }

            appendLine("cat > \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" <<'AELAUNCHEOF'")
            appendLine("#!/bin/sh")
            appendLine("echo \"\$\$\" > \"\$XDG_RUNTIME_DIR/aegis-de.pgid\"")
            DesktopAudioScripts.launchAudioInSessionLines().forEach(::appendLine)
            when (pid) {
                ID_XFCE -> {
                    appendLine("export XDG_CURRENT_DESKTOP=XFCE")
                    appendLine("export DESKTOP_SESSION=xfce")
                    appendLine("rm -f \"\$BUS_SOCK\"")
                    appendLine("dbus-daemon --session --address=\"unix:path=\$BUS_SOCK\" --nofork >/tmp/aegis-dbus.log 2>&1 &")
                    appendLine("for _w in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do")
                    appendLine("  [ -S \"\$BUS_SOCK\" ] && break")
                    appendLine("  sleep 0.1")
                    appendLine("done")
                    appendLine("if command -v xfconf-query >/dev/null 2>&1; then")
                    if (safeDpi == 96) {
                        appendLine("  xfconf-query -c xsettings -p /Xft/DPI >/dev/null 2>&1 || xfconf-query -c xsettings -p /Xft/DPI -n -t int -s 96 2>/dev/null || true")
                    } else {
                        appendLine("  xfconf-query -c xsettings -p /Xft/DPI -s $safeDpi 2>/dev/null || xfconf-query -c xsettings -p /Xft/DPI -n -t int -s $safeDpi 2>/dev/null || true")
                    }
                    if (safeCursor == 24) {
                        appendLine("  xfconf-query -c xsettings -p /Gtk/CursorThemeSize >/dev/null 2>&1 || xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s 24 2>/dev/null || true")
                    } else {
                        appendLine("  xfconf-query -c xsettings -p /Gtk/CursorThemeSize -s $safeCursor 2>/dev/null || xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s $safeCursor 2>/dev/null || true")
                    }
                    appendLine("fi")
                    appendLine("exec startxfce4")
                }
                ID_LXQT -> {
                    appendLine("export XDG_CURRENT_DESKTOP=LXQt")
                    appendLine("export DESKTOP_SESSION=lxqt")
                    appendLine("rm -f \"\$BUS_SOCK\"")
                    appendLine("dbus-daemon --session --address=\"unix:path=\$BUS_SOCK\" --nofork >/tmp/aegis-dbus.log 2>&1 &")
                    appendLine("for _w in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do")
                    appendLine("  [ -S \"\$BUS_SOCK\" ] && break")
                    appendLine("  sleep 0.1")
                    appendLine("done")
                    appendLine("exec startlxqt")
                }
                else -> {
                    appendLine("openbox >/tmp/openbox.log 2>&1 &")
                    appendLine("OB_PID=\$!")
                    appendLine("sleep 0.4")
                    appendLine("if command -v xterm >/dev/null 2>&1; then")
                    appendLine("  xterm -geometry 80x24+40+40 -bg \"#121417\" -fg \"#E5E7EB\" -cr \"#7FA7D6\" -fa Monospace -fs 11 -title \"AegisBox Terminal\" -e /bin/sh -c 'uname -sr; id; exec /bin/sh' >/dev/null 2>&1 &")
                    appendLine("elif command -v xfce4-terminal >/dev/null 2>&1; then")
                    appendLine("  xfce4-terminal >/dev/null 2>&1 &")
                    appendLine("elif command -v qterminal >/dev/null 2>&1; then")
                    appendLine("  qterminal >/dev/null 2>&1 &")
                    appendLine("fi")
                    appendLine("wait \"\$OB_PID\"")
                }
            }
            appendLine("AELAUNCHEOF")
            appendLine("chmod 700 \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\"")
            appendLine("if command -v setsid >/dev/null 2>&1; then")
            appendLine("  nohup setsid \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" </dev/null >/tmp/aegis-desktop.log 2>&1 &")
            appendLine("else")
            appendLine("  nohup \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" </dev/null >/tmp/aegis-desktop.log 2>&1 &")
            appendLine("fi")
            appendLine("sleep 0.6")
            appendLine("de_pgid=\$(cat \"\$PGID_FILE\" 2>/dev/null || true)")
            appendLine("if [ -z \"\$de_pgid\" ] || ! kill -0 \"\$de_pgid\" 2>/dev/null; then")
            appendLine("  echo \"Desktop session exited immediately\" >&2")
            appendLine("  tail -n 12 /tmp/aegis-desktop.log /tmp/aegis-dbus.log 2>/dev/null >&2 || true")
            appendLine("  exit 1")
            appendLine("fi")
            appendLine("if ! command -v pulseaudio >/dev/null 2>&1; then echo \"${DesktopAudioScripts.SENTINEL_AUDIO_UNAVAILABLE}\"; fi")
            appendLine("echo \"X11_DESKTOP_LAUNCHED:$pid\"")
        }
    }

    /**
     * Lightweight non-blocking `xrdb -merge` + Xfce4 `xfconf-query` to apply DPI & cursor size live.
     * Baseline `(96, 24)` only seeds missing properties so custom guest DPI/cursor choices persist.
     */
    fun applyRuntimeDpiCursorScript(dpi: Int, cursorSize: Int): String {
        val d = dpi.coerceIn(72, 240)
        val c = cursorSize.coerceIn(16, 64)
        val xrdbDpi = if (d == 96) {
            "(xrdb -query 2>/dev/null | grep -qi '^Xft\\.dpi:' || printf 'Xft.dpi: 96\\n' | xrdb -merge 2>/dev/null)"
        } else {
            "printf 'Xft.dpi: $d\\n' | xrdb -merge 2>/dev/null"
        }
        val xrdbCursor = if (c == 24) {
            "(xrdb -query 2>/dev/null | grep -qi '^Xcursor\\.size:' || printf 'Xcursor.size: 24\\n' | xrdb -merge 2>/dev/null)"
        } else {
            "printf 'Xcursor.size: $c\\n' | xrdb -merge 2>/dev/null"
        }
        val xfconfDpi = if (d == 96) {
            "xfconf-query -c xsettings -p /Xft/DPI >/dev/null 2>&1 || xfconf-query -c xsettings -p /Xft/DPI -n -t int -s 96 2>/dev/null || true"
        } else {
            "xfconf-query -c xsettings -p /Xft/DPI -s $d 2>/dev/null || xfconf-query -c xsettings -p /Xft/DPI -n -t int -s $d 2>/dev/null || true"
        }
        val xfconfCursor = if (c == 24) {
            "xfconf-query -c xsettings -p /Gtk/CursorThemeSize >/dev/null 2>&1 || xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s 24 2>/dev/null || true"
        } else {
            "xfconf-query -c xsettings -p /Gtk/CursorThemeSize -s $c 2>/dev/null || xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s $c 2>/dev/null || true"
        }
        return "export DISPLAY=:0; rdir=\"\${XDG_RUNTIME_DIR:-/run/user/\$(id -u)}\"; " +
            "if command -v xrdb >/dev/null 2>&1; then $xrdbDpi || true; $xrdbCursor || true; fi; " +
            "if [ -S \"\$rdir/bus\" ] && command -v xfconf-query >/dev/null 2>&1; then " +
            "export DBUS_SESSION_BUS_ADDRESS=\"unix:path=\$rdir/bus\"; " +
            "$xfconfDpi; $xfconfCursor; fi"
    }

    private val APK_PROGRESS_RE = Regex("^\\((\\d+)/(\\d+)\\)\\s+(?:Installing|Upgrading|Purging)\\s+(.+)$")
    private val PACMAN_PROGRESS_RE = Regex("^\\(\\s*(\\d+)/(\\d+)\\)\\s+(?:installing|upgrading|checking)\\s+(.+)$", RegexOption.IGNORE_CASE)

    /** Smooth asymptotic step within `[lo, hi]` that strictly increases without flatlining. */
    private fun asymptoticStep(current: Float, lo: Float, hi: Float, factor: Float): Float {
        val base = current.coerceAtLeast(lo).coerceAtMost(hi)
        if (base >= hi) return hi
        val delta = (hi - base) * factor
        return (base + delta).coerceAtMost(hi)
    }

    /** Parse a single package-manager line into a strictly monotonic stage, asymptotic progress & live counter. */
    fun parseProgressLine(
        rawLine: String,
        previous: DesktopInstallProgress,
    ): DesktopInstallProgress {
        val line = rawLine.trim()
        if (line.isEmpty()) return previous

        fun advance(
            cand: DesktopInstallStage,
            frac: Float,
            detail: String,
            count: Int = previous.pkgCount,
        ): DesktopInstallProgress {
            val stage = if (cand.ordinal >= previous.stage.ordinal) cand else previous.stage
            return DesktopInstallProgress(
                stage = stage,
                progress = maxOf(previous.progress, frac.coerceIn(0f, 0.99f)),
                detailLine = detail,
                pkgCount = count,
            )
        }

        when (line) {
            "AEGIS_STAGE:PREPARING" -> return advance(DesktopInstallStage.PREPARING, 0.08f, "")
            "AEGIS_STAGE:UPDATING_INDEX" -> return advance(DesktopInstallStage.UPDATING_INDEX, 0.20f, "")
            "AEGIS_STAGE:DOWNLOADING" -> return advance(DesktopInstallStage.DOWNLOADING, 0.26f, "")
            "AEGIS_STAGE:INSTALLING" -> return advance(DesktopInstallStage.INSTALLING, 0.28f, "")
            "AEGIS_STAGE:CONFIGURING" -> return advance(DesktopInstallStage.CONFIGURING, 0.92f, "")
        }

        APK_PROGRESS_RE.matchEntire(line)?.let { m ->
            val cur = m.groupValues[1].toFloatOrNull() ?: 1f
            val tot = (m.groupValues[2].toFloatOrNull() ?: 1f).coerceAtLeast(1f)
            val frac = (0.28f + 0.64f * (cur / tot)).coerceIn(0.28f, 0.92f)
            return advance(DesktopInstallStage.INSTALLING, frac, line, cur.toInt())
        }
        PACMAN_PROGRESS_RE.matchEntire(line)?.let { m ->
            val cur = m.groupValues[1].toFloatOrNull() ?: 1f
            val tot = (m.groupValues[2].toFloatOrNull() ?: 1f).coerceAtLeast(1f)
            val frac = (0.45f + 0.47f * (cur / tot)).coerceIn(0.45f, 0.92f)
            return advance(DesktopInstallStage.INSTALLING, frac, line, cur.toInt())
        }

        return when {
            line.startsWith("Hit:") || line.startsWith("Ign:") || line.startsWith("fetch ") || line.startsWith(":: Synchronizing") -> {
                val frac = asymptoticStep(previous.progress, 0.20f, 0.255f, 0.10f)
                advance(DesktopInstallStage.UPDATING_INDEX, frac, line)
            }
            line.startsWith("Get:") -> {
                val isAptIndexFetch = previous.stage == DesktopInstallStage.UPDATING_INDEX &&
                    (line.contains(" InRelease") || line.contains(" Release") ||
                        line.contains(" Packages") || line.contains(" Translation-"))
                if (isAptIndexFetch) {
                    val frac = asymptoticStep(previous.progress, 0.20f, 0.255f, 0.08f)
                    advance(DesktopInstallStage.UPDATING_INDEX, frac, line)
                } else {
                    val nextCount = previous.pkgCount + 1
                    val frac = asymptoticStep(previous.progress, 0.26f, 0.68f, 0.008f)
                    advance(DesktopInstallStage.DOWNLOADING, frac, "[#$nextCount] $line", nextCount)
                }
            }
            line.startsWith("downloading ") -> {
                val nextCount = previous.pkgCount + 1
                val frac = asymptoticStep(previous.progress, 0.26f, 0.45f, 0.020f)
                advance(DesktopInstallStage.DOWNLOADING, frac, "[#$nextCount] $line", nextCount)
            }
            line.startsWith("Unpacking ") -> {
                val nextCount = previous.pkgCount + 1
                val frac = asymptoticStep(previous.progress, 0.68f, 0.86f, 0.022f)
                advance(DesktopInstallStage.INSTALLING, frac, "[#$nextCount] $line", nextCount)
            }
            line.startsWith("Setting up ") || line.startsWith("Processing triggers ") -> {
                val nextCount = previous.pkgCount + 1
                val frac = asymptoticStep(previous.progress, 0.86f, 0.95f, 0.025f)
                advance(DesktopInstallStage.CONFIGURING, frac, "[#$nextCount] $line", nextCount)
            }
            else -> previous.copy(detailLine = line)
        }
    }
}
