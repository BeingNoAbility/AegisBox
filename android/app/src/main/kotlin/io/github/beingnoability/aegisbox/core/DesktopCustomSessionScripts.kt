package io.github.beingnoability.aegisbox.core

/**
 * Distro-agnostic custom `~/.xinitrc` and Raw X11 (`:0`) desktop session scripts.
 *
 * Enables any Linux distribution or custom SAF rootfs (Fedora, Void, Gentoo, NixOS, or custom
 * window managers like `i3`/`fluxbox`/`awesome`) to use AegisBox's built-in headless `Xlorie`
 * display and PulseAudio bridge without requiring `apk`/`apt`/`pacman` or `xsetroot`.
 */
object DesktopCustomSessionScripts {
    const val SESSION_XINITRC = "xinitrc"
    const val SESSION_RAW_X11 = "raw_x11"
    const val SENTINEL_XINITRC_LAUNCHED = "X11_XINITRC_LAUNCHED"
    const val SENTINEL_RAW_LAUNCHED = "X11_RAW_LAUNCHED"

    /** Fast Lane A check for a non-empty regular user `~/.xinitrc` file (never blocks on FIFO/dir). */
    fun checkXinitrcScript(): String = """
        export HOME=/home/aegis
        [ -f "${'$'}HOME/.xinitrc" ] && [ -s "${'$'}HOME/.xinitrc" ]
    """.trimIndent()

    private fun appendSessionPrelude(sb: StringBuilder, dpi: Int, cursorSize: Int) {
        val safeDpi = dpi.coerceIn(72, 240)
        val safeCursor = cursorSize.coerceIn(16, 64)
        sb.appendLine("export PATH=/usr/local/bin:/usr/bin:/bin")
        sb.appendLine("export DISPLAY=:0")
        sb.appendLine("export HOME=/home/aegis")
        sb.appendLine("export XCURSOR_SIZE=$safeCursor")
        sb.appendLine("if [ -z \"\$XDG_RUNTIME_DIR\" ]; then export XDG_RUNTIME_DIR=\"/run/user/\$(id -u)\"; fi")
        sb.appendLine("mkdir -p \"\$XDG_RUNTIME_DIR\" 2>/dev/null || true")
        sb.appendLine("chmod 700 \"\$XDG_RUNTIME_DIR\" 2>/dev/null || true")
        sb.appendLine("export BUS_SOCK=\"\$XDG_RUNTIME_DIR/bus\"")
        sb.appendLine("export DBUS_SESSION_BUS_ADDRESS=\"unix:path=\$BUS_SOCK\"")
        sb.appendLine("export GDK_BACKEND=x11")
        sb.appendLine("export QT_QPA_PLATFORM=xcb")
        sb.appendLine("if [ -z \"\$LD_PRELOAD\" ] && [ -n \"\$AEGIS_SYSVSHM_SHIM\" ] && [ -f /run/aegis/bin/libaegis-sysvshm.so ]; then")
        sb.appendLine("  export LD_PRELOAD=/run/aegis/bin/libaegis-sysvshm.so")
        sb.appendLine("fi")
        sb.appendLine("PGID_FILE=\"\$XDG_RUNTIME_DIR/aegis-de.pgid\"")
        sb.appendLine("if [ -f \"\$PGID_FILE\" ]; then")
        sb.appendLine("  old_pgid=\$(cat \"\$PGID_FILE\" 2>/dev/null || true)")
        sb.appendLine("  if [ -n \"\$old_pgid\" ] && [ \"\$old_pgid\" -gt 1 ] 2>/dev/null; then")
        sb.appendLine("    kill -TERM -\"\$old_pgid\" 2>/dev/null || kill -TERM \"\$old_pgid\" 2>/dev/null || true")
        sb.appendLine("    for _k in 1 2 3 4 5 6; do kill -0 -\"\$old_pgid\" 2>/dev/null || break; sleep 0.2; done")
        sb.appendLine("    kill -KILL -\"\$old_pgid\" 2>/dev/null || kill -KILL \"\$old_pgid\" 2>/dev/null || true")
        sb.appendLine("  fi")
        sb.appendLine("  rm -rf \"\$PGID_FILE\" \"\$BUS_SOCK\" \"\$XDG_RUNTIME_DIR/pulse\"")
        sb.appendLine("fi")
        sb.appendLine("ready=0")
        sb.appendLine("for _i in 1 2 3 4 5 6 7 8 9 10 11 12; do")
        sb.appendLine("  if [ -S /tmp/.X11-unix/X0 ]; then ready=1; break; fi")
        sb.appendLine("  sleep 0.25")
        sb.appendLine("done")
        sb.appendLine("if [ \"\$ready\" -ne 1 ]; then echo \"Xlorie :0 display socket not ready\"; exit 1; fi")
        sb.appendLine("command -v xsetroot >/dev/null 2>&1 && xsetroot -solid \"#1A1D21\" 2>/dev/null || true")
        sb.appendLine("command -v xset >/dev/null 2>&1 && xset s off -dpms 2>/dev/null || true")
        sb.appendLine("if command -v xrdb >/dev/null 2>&1; then")
        sb.appendLine("  printf 'Xft.dpi: $safeDpi\\nXcursor.size: $safeCursor\\n' | xrdb -merge 2>/dev/null || true")
        sb.appendLine("fi")
    }

    /**
     * Launch user's `~/.xinitrc` inside an isolated `setsid()` PGID with PulseAudio + on-demand
     * audio bridge, optional path-based D-Bus, and 100% POSIX shebang detection (`head -n 1`).
     */
    fun startXinitrcSessionScript(dpi: Int = 96, cursorSize: Int = 24): String = buildString {
        appendSessionPrelude(this, dpi, cursorSize)
        appendLine("if [ ! -f \"\$HOME/.xinitrc\" ] || [ ! -s \"\$HOME/.xinitrc\" ]; then echo \"Missing ~/.xinitrc\" >&2; exit 1; fi")
        appendLine("cat > \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" <<'AELAUNCHEOF'")
        appendLine("#!/bin/sh")
        appendLine("echo \"\$\$\" > \"\$XDG_RUNTIME_DIR/aegis-de.pgid\"")
        DesktopAudioScripts.launchAudioInSessionLines().forEach(::appendLine)
        appendLine("if command -v dbus-daemon >/dev/null 2>&1; then")
        appendLine("  rm -f \"\$BUS_SOCK\"")
        appendLine("  dbus-daemon --session --address=\"unix:path=\$BUS_SOCK\" --nofork >/tmp/aegis-dbus.log 2>&1 &")
        appendLine("  for _w in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do [ -S \"\$BUS_SOCK\" ] && break; sleep 0.1; done")
        appendLine("fi")
        appendLine("if [ -x \"\$HOME/.xinitrc\" ] && head -n 1 \"\$HOME/.xinitrc\" 2>/dev/null | grep -q '^#!'; then")
        appendLine("  exec \"\$HOME/.xinitrc\"")
        appendLine("else")
        appendLine("  exec sh \"\$HOME/.xinitrc\"")
        appendLine("fi")
        appendLine("AELAUNCHEOF")
        appendLine("chmod 700 \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\"")
        appendLine("if command -v setsid >/dev/null 2>&1; then")
        appendLine("  nohup setsid \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" </dev/null >/tmp/aegis-desktop.log 2>&1 &")
        appendLine("else")
        appendLine("  nohup \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" </dev/null >/tmp/aegis-desktop.log 2>&1 &")
        appendLine("fi")
        appendLine("sleep 0.6")
        appendLine("de_pgid=\$(cat \"\$PGID_FILE\" 2>/dev/null || true)")
        appendLine("if [ -z \"\$de_pgid\" ] || (! kill -0 -\"\$de_pgid\" 2>/dev/null && ! kill -0 \"\$de_pgid\" 2>/dev/null); then")
        appendLine("  echo \"~/.xinitrc session exited immediately\" >&2")
        appendLine("  tail -n 12 /tmp/aegis-desktop.log /tmp/aegis-dbus.log 2>/dev/null >&2 || true")
        appendLine("  exit 1")
        appendLine("fi")
        appendLine("if ! command -v pulseaudio >/dev/null 2>&1; then echo \"${DesktopAudioScripts.SENTINEL_AUDIO_UNAVAILABLE}\"; fi")
        appendLine("echo \"$SENTINEL_XINITRC_LAUNCHED\"")
    }

    /**
     * Prepare Raw X11 (`:0`) display canvas for custom rootfs / unsupported package managers /
     * Terminal-launched GUI workflows. Starts PulseAudio + audio bridge and path-based D-Bus when
     * installed, and succeeds cleanly even on ultra-minimal rootfs with neither daemon present.
     */
    fun startRawX11SessionScript(dpi: Int = 96, cursorSize: Int = 24): String = buildString {
        appendSessionPrelude(this, dpi, cursorSize)
        appendLine("has_bg=0")
        appendLine("if command -v pulseaudio >/dev/null 2>&1 || command -v dbus-daemon >/dev/null 2>&1; then has_bg=1; fi")
        appendLine("if [ \"\$has_bg\" -eq 1 ]; then")
        appendLine("  cat > \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" <<'AELAUNCHEOF'")
        appendLine("#!/bin/sh")
        appendLine("echo \"\$\$\" > \"\$XDG_RUNTIME_DIR/aegis-de.pgid\"")
        DesktopAudioScripts.launchAudioInSessionLines().forEach(::appendLine)
        appendLine("if command -v dbus-daemon >/dev/null 2>&1; then")
        appendLine("  rm -f \"\$BUS_SOCK\"")
        appendLine("  dbus-daemon --session --address=\"unix:path=\$BUS_SOCK\" --nofork >/tmp/aegis-dbus.log 2>&1 &")
        appendLine("  for _w in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do [ -S \"\$BUS_SOCK\" ] && break; sleep 0.1; done")
        appendLine("fi")
        appendLine("wait")
        appendLine("AELAUNCHEOF")
        appendLine("  chmod 700 \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\"")
        appendLine("  if command -v setsid >/dev/null 2>&1; then")
        appendLine("    nohup setsid \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" </dev/null >/tmp/aegis-desktop.log 2>&1 &")
        appendLine("  else")
        appendLine("    nohup \"\$XDG_RUNTIME_DIR/aegis-launch-de.sh\" </dev/null >/tmp/aegis-desktop.log 2>&1 &")
        appendLine("  fi")
        appendLine("  sleep 0.3")
        appendLine("fi")
        appendLine("if ! command -v pulseaudio >/dev/null 2>&1; then echo \"${DesktopAudioScripts.SENTINEL_AUDIO_UNAVAILABLE}\"; fi")
        appendLine("echo \"$SENTINEL_RAW_LAUNCHED\"")
    }
}
