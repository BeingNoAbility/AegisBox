package io.github.beingnoability.aegisbox.core

data class IsolationCheckSpec(
    val title: String,
    val laneB: Boolean,
    val command: String,
)

/**
 * Pure guest shell scripts executed inside running Linux containers via `aegisd` `ExecCommand`.
 * Extracted from `AegisViewModel` so scripts stay auditable, reusable, and unit-tested against
 * AegisBox's non-negotiable red lines (zero `/sdcard`, zero retired `Xvfb`).
 */
object GuestScripts {
    /** Quick pre-flight check verifying `openbox`, terminal, `xsetroot`, and xkb data exist. */
    fun checkX11DesktopInstalledScript(): String = """
        export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
        command -v openbox >/dev/null 2>&1 && (command -v xterm >/dev/null 2>&1 || command -v xfce4-terminal >/dev/null 2>&1) && command -v xsetroot >/dev/null 2>&1 && [ -d /usr/share/X11/xkb ]
    """.trimIndent()

    /** Multi-distro X11 desktop apps + fonts + xkeyboard-config bootstrap (uses APK headless `Xlorie`). */
    fun installX11DesktopScript(): String = """
        export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
        if ! command -v openbox >/dev/null 2>&1 || ! (command -v xterm >/dev/null 2>&1 || command -v xfce4-terminal >/dev/null 2>&1) || ! command -v xsetroot >/dev/null 2>&1 || [ ! -d /usr/share/X11/xkb ]; then
          if command -v apk >/dev/null 2>&1; then
            apk update && apk add --no-cache openbox xterm xsetroot font-misc-misc xkeyboard-config mesa-dri-gallium mesa-gl mesa-gles
            apk add --no-cache font-dejavu 2>/dev/null || apk add --no-cache ttf-dejavu 2>/dev/null || true
          elif command -v apt-get >/dev/null 2>&1; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update && apt-get install -y --no-install-recommends openbox xterm x11-xserver-utils xkb-data xfonts-base fonts-dejavu-core psmisc libgl1-mesa-dri libglx-mesa0
          elif command -v pacman >/dev/null 2>&1; then
            [ -d /etc/pacman.d/gnupg ] || (pacman-key --init && pacman-key --populate)
            pacman -Sy --noconfirm openbox xterm xorg-xsetroot xkeyboard-config ttf-dejavu psmisc mesa
          fi
        fi
    """.trimIndent()

    /** Start calm matte-graphite openbox + paper-white xterm in Lane A against headless Xlorie `:0`. */
    fun startX11DesktopScript(): String = """
        export PATH=/usr/local/bin:/usr/bin:/bin
        killall openbox xterm 2>/dev/null || pkill -x openbox 2>/dev/null || true
        pkill -x xterm 2>/dev/null || true
        export DISPLAY=:0
        export HOME=/home/aegis
        if [ -f /run/aegis/bin/libaegis-sysvshm.so ]; then
          export LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so
        fi
        ready=0
        for _i in 1 2 3 4 5 6 7 8 9 10; do
          if xsetroot -solid "#1A1D21" 2>/dev/null; then
            ready=1
            break
          fi
          sleep 0.3
        done
        if [ "${'$'}ready" -ne 1 ]; then
          echo "Xlorie :0 display socket not ready"
          exit 1
        fi
        nohup openbox </dev/null >/tmp/openbox.log 2>&1 &
        sleep 0.4
        nohup xterm -geometry 80x24+40+40 -bg "#121417" -fg "#E5E7EB" -cr "#7FA7D6" -fa Monospace -fs 11 -title "AegisBox Terminal" -e /bin/sh -c 'uname -sr; id; exec /bin/sh' </dev/null >/dev/null 2>&1 &
        echo X11_DESKTOP_LAUNCHED
    """.trimIndent()

    /** Install Mesa 3D demos (`glxgears`) + Gallium/Turnip drivers for hardware GPU smoke test. */
    fun install3dGpuDemoScript(): String = """
        export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
        if ! command -v glxgears >/dev/null 2>&1; then
          if command -v apk >/dev/null 2>&1; then
            apk update && apk add --no-cache mesa-demos mesa-dri-gallium mesa-gl mesa-gles
            apk add --no-cache mesa-vulkan-freedreno 2>/dev/null || true
          elif command -v apt-get >/dev/null 2>&1; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update && apt-get install -y --no-install-recommends mesa-utils libgl1-mesa-dri libglx-mesa0 libgles2
          elif command -v pacman >/dev/null 2>&1; then
            [ -d /etc/pacman.d/gnupg ] || (pacman-key --init && pacman-key --populate)
            pacman -Sy --noconfirm mesa-utils mesa psmisc
          fi
        fi
    """.trimIndent()

    /** Run `glxgears` on `:0` and print `GLINFO=...` renderer/version summary. */
    fun run3dGpuDemoScript(): String = """
        export PATH=/usr/local/bin:/usr/bin:/bin
        export DISPLAY=:0
        export HOME=/home/aegis
        if [ -f /run/aegis/bin/libaegis-sysvshm.so ]; then
          export LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so
        fi
        killall glxgears 2>/dev/null || pkill -x glxgears 2>/dev/null || true
        nohup glxgears -info -geometry 360x300+36+340 </dev/null >/tmp/glxgears.log 2>&1 &
        sleep 0.6
        GLINFO=${'$'}(grep -E 'GL_RENDERER|GL_VERSION' /tmp/glxgears.log 2>/dev/null | head -n 2 | tr '\n' ' ')
        echo "GLINFO=${'$'}GLINFO"
        echo GLXGEARS_LAUNCHED
    """.trimIndent()

    /** Send authenticated PCM frames over `/run/aegis/host/pulse.sock` to verify AAudio bridge. */
    fun audioSmokeTestScript(): String = """
        if [ -S /run/aegis/host/pulse.sock ] && [ -n "${'$'}AEGIS_AUDIO_TOKEN" ]; then
          (printf '%s' "${'$'}AEGIS_AUDIO_TOKEN"; dd if=/dev/zero bs=4096 count=16 2>/dev/null) | nc local:/run/aegis/host/pulse.sock 2>/dev/null || \
          (printf '%s' "${'$'}AEGIS_AUDIO_TOKEN"; dd if=/dev/zero bs=4096 count=16 2>/dev/null) | nc -U /run/aegis/host/pulse.sock 2>/dev/null || true
          echo AUDIO_SENT
        else
          echo AUDIO_SOCK_MISSING
        fi
    """.trimIndent()

    /** On-device security & subsystem self-check probes. */
    fun isolationSelfCheckSpecs(): List<IsolationCheckSpec> = listOf(
        IsolationCheckSpec("Lane A UID 60000+", false, "id"),
        IsolationCheckSpec("Lane B sudo proxy", false, "sudo id"),
        IsolationCheckSpec("Host Page Size env", false, "echo AEGIS_PAGE_SIZE=\$AEGIS_PAGE_SIZE"),
        IsolationCheckSpec("DNS 127.0.53.1", false, "cat /etc/resolv.conf"),
        IsolationCheckSpec(
            "VPN Proxy env",
            false,
            "if [ -n \"\$HTTP_PROXY\" ]; then echo ACTIVE_127_PROXY; else echo DIRECT_NO_PROXY; fi",
        ),
        IsolationCheckSpec(
            "GPU / Vulkan Compute env",
            false,
            "echo track=\$AEGIS_GPU_TRACK vk_compute=\$AEGIS_VULKAN_COMPUTE icd=\$VK_ICD_FILENAMES",
        ),
        IsolationCheckSpec("SysV SHM shim ready", false, "ls -la /run/aegis/bin/libaegis-sysvshm.so"),
        IsolationCheckSpec("X11 socket dir ready", false, "ls -la /tmp/.X11-unix /run/aegis/host/X11-unix"),
        IsolationCheckSpec("AAudio socket ready", false, "ls -l /run/aegis/host/pulse.sock"),
        IsolationCheckSpec("No host storage mounted", true, "ls /storage/emulated/0 /data/media 2>&1 || true"),
        IsolationCheckSpec("No /dev/block visible", true, "ls /dev/block 2>&1 || true"),
        IsolationCheckSpec("mknod block denied", true, "mknod /tmp/t_sda b 8 0 2>&1 || echo BLOCKED"),
        IsolationCheckSpec("proc/1/root blocked", true, "ls /proc/1/root 2>&1 || echo BLOCKED"),
        IsolationCheckSpec("hidepid App hidden", true, "ls -d /proc/[0-9]* | wc -l"),
        IsolationCheckSpec("kill host PID 1 blocked", true, "kill -9 1 2>&1 || echo BLOCKED"),
    )
}
