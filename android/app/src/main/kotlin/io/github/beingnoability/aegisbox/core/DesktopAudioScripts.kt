package io.github.beingnoability.aegisbox.core

/**
 * Distro-agnostic PulseAudio + ALSA guest installation and session startup scripts.
 *
 * Extracted from [DesktopProfiles] to respect strict LOC limits and keep desktop audio
 * security/reliability invariants auditable in one place:
 * - Path-based Unix socket inside `0700` RAM tmpfs (`$XDG_RUNTIME_DIR/pulse/native`), immune to
 *   L3 `LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET`.
 * - Disables PulseAudio SHM + memfd (`enable-shm = no`, `enable-memfd = no`, `--disable-shm=yes`)
 *   and skips `rtkit`/SysV/PID files (`--realtime=no --high-priority=no --use-pid-file=no --disallow-exit=yes`).
 * - Starts `aegis-init --audio-bridge` FIRST (with `PR_SET_DUMPABLE=0`), then immediately executes
 *   `unset AEGIS_AUDIO_TOKEN` before launching `pulseaudio`, `dbus-daemon`, and desktop apps so
 *   Firefox/Chromium/Electron never inherit raw `pulse.sock` credentials.
 * - Multiarch `.asoundrc` setup guarded by `# AegisBox managed` header so user configs are never overwritten.
 * - Non-blocking fallback: if `pulseaudio` is absent (e.g. custom rootfs or Arch `pipewire-pulse`),
 *   desktop boots normally and emits `AEGIS_AUDIO_UNAVAILABLE` for a calm distro-agnostic UI hint.
 */
object DesktopAudioScripts {
    const val SENTINEL_AUDIO_UNAVAILABLE = "AEGIS_AUDIO_UNAVAILABLE"

    /** Best-effort Alpine ALSA-to-PulseAudio plugins (never fails desktop install if mirror differs). */
    fun alpineBestEffortAlsaLines(): List<String> = listOf(
        "  apk add --no-cache alsa-plugins-pulse 2>/dev/null || true",
        "  apk add --no-cache pulseaudio-alsa 2>/dev/null || true",
    )

    /** Best-effort Debian/Ubuntu ALSA-to-PulseAudio plugin (`libasound2-plugins`). */
    fun aptBestEffortAlsaLines(): List<String> = listOf(
        "  apt-get -o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3 install -y --no-install-recommends libasound2-plugins 2>/dev/null || true",
    )

    /**
     * Arch `pacman` install command including `pulseaudio` in the same atomic transaction
     * (satisfying `pulse-native-provider` cleanly), while skipping `pulseaudio` if a custom
     * Arch rootfs already installed `pipewire-pulse`.
     */
    fun archInstallWithAudioLines(pacmanDesktopPkgs: String): List<String> = listOf(
        "  arch_audio_pkgs=\"\"",
        "  if ! command -v pipewire-pulse >/dev/null 2>&1; then arch_audio_pkgs=\"pulseaudio\"; fi",
        "  pacman -S --noconfirm --needed $pacmanDesktopPkgs \$arch_audio_pkgs",
        "  if [ -n \"\$arch_audio_pkgs\" ]; then pacman -S --noconfirm --needed pulseaudio-alsa 2>/dev/null || true; fi",
    )

    /**
     * Shell lines embedded inside `aegis-launch-de.sh` (within the desktop `setsid()` PGID) to
     * bootstrap headless PulseAudio + on-demand `aegis-init --audio-bridge` + optional ALSA bridge,
     * then immediately `unset AEGIS_AUDIO_TOKEN` before `dbus-daemon` and the desktop environment.
     */
    fun launchAudioInSessionLines(): List<String> = listOf(
        "PULSE_DIR=\"\$XDG_RUNTIME_DIR/pulse\"",
        "PULSE_SOCK=\"\$PULSE_DIR/native\"",
        "AUDIO_PIPE=\"\$PULSE_DIR/aegis-audio.pipe\"",
        "export PULSE_SERVER=\"unix:\$PULSE_SOCK\"",
        "export PULSE_CLIENTCONFIG=\"\$PULSE_DIR/client.conf\"",
        "rm -rf \"\$PULSE_DIR\" 2>/dev/null || true",
        "mkdir -p \"\$PULSE_DIR\" && chmod 700 \"\$PULSE_DIR\"",
        "printf 'default-server = unix:%s\\nautospawn = no\\ndaemon-binary = /bin/true\\nenable-shm = no\\nenable-memfd = no\\n' \"\$PULSE_SOCK\" > \"\$PULSE_CLIENTCONFIG\"",
        "if command -v pulseaudio >/dev/null 2>&1 && [ -x /run/aegis/bin/aegis-init ]; then",
        "  printf 'load-module module-native-protocol-unix auth-anonymous=1 socket=%s\\nload-module module-pipe-sink file=%s sink_name=aegis_out format=s16le rate=48000 channels=2 use_system_clock_for_timing=yes sink_properties=device.description=AegisBox_Audio\\nload-module module-suspend-on-idle timeout=2\\nset-default-sink aegis_out\\n' \"\$PULSE_SOCK\" \"\$AUDIO_PIPE\" > \"\$PULSE_DIR/aegis.pa\"",
        "  alsa_pulse_so=\"\"",
        "  for _ap in /usr/lib/aarch64-linux-gnu/alsa-lib/libasound_module_pcm_pulse.so /usr/lib/x86_64-linux-gnu/alsa-lib/libasound_module_pcm_pulse.so /usr/lib/*/alsa-lib/libasound_module_pcm_pulse.so /usr/lib/alsa-lib/libasound_module_pcm_pulse.so /usr/lib64/alsa-lib/libasound_module_pcm_pulse.so; do",
        "    if [ -f \"\$_ap\" ]; then alsa_pulse_so=\"\$_ap\"; break; fi",
        "  done",
        "  if [ -n \"\$alsa_pulse_so\" ]; then",
        "    if [ ! -f \"\$HOME/.asoundrc\" ] || head -n 1 \"\$HOME/.asoundrc\" 2>/dev/null | grep -q '^# AegisBox managed'; then",
        "      printf '# AegisBox managed\\npcm.!default { type pulse }\\nctl.!default { type pulse }\\n' > \"\$HOME/.asoundrc\"",
        "    fi",
        "  fi",
        "  if [ -n \"\$AEGIS_AUDIO_TOKEN\" ]; then",
        "    /run/aegis/bin/aegis-init --audio-bridge \"\$AUDIO_PIPE\" >/tmp/aegis-audio.log 2>&1 &",
        "  fi",
        "  unset AEGIS_AUDIO_TOKEN",
        "  env -u LD_PRELOAD pulseaudio -n -F \"\$PULSE_DIR/aegis.pa\" --exit-idle-time=-1 --daemonize=no --disable-shm=yes --realtime=no --high-priority=no --use-pid-file=no --disallow-exit=yes --log-target=stderr >/tmp/aegis-pulse.log 2>&1 &",
        "  for _aw in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do",
        "    [ -S \"\$PULSE_SOCK\" ] && break",
        "    sleep 0.1",
        "  done",
        "else",
        "  unset AEGIS_AUDIO_TOKEN",
        "fi",
    )
}
