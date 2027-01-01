package io.github.beingnoability.aegisbox.core

data class GuestSshProbe(
    val installed: Boolean = false,
    val running: Boolean = false,
    val pid: Int? = null,
    val packageManager: String = "unknown",
)

/**
 * Generates pure POSIX `/bin/sh` scripts for out-of-the-box Dropbear SSH inside Linux hosts
 * over existing `DaemonGateway.execCommand(...)` (zero Rust protocol changes).
 *
 * Security & Lifecycle Invariants:
 * - Lane B (`laneB = true`) is used STRICTLY for package installation and `/usr/libexec/sftp-server`
 *   compatibility symlinking (never installs Debian's `dropbear` metapackage or enables `sshd`).
 * - Lane A (`UID 8000 + inst_id`) runs Dropbear permanently unprivileged with `-w -s -e -K 30`
 *   (key-only, no root login, no passwords).
 * - `unset AEGIS_AUDIO_TOKEN AEGIS_SUDO_TOKEN` ALWAYS runs before `dropbear -e` so SSH clients
 *   inherit proxy/timezone/PATH/DISPLAY without leaking host-bridge auth tokens.
 * - `authorized_keys` updates are atomic (`mktemp` -> `chmod 600` -> `mv -f`) with single-quoted
 *   heredocs and managed boundary markers that preserve any user-added keys outside the markers.
 */
object DistroSshProfiles {
    const val EXIT_UNSUPPORTED_PM = 42
    const val MARKER_UNSUPPORTED_PM = "AEGIS_SSH_UNSUPPORTED_PM"
    const val MARKER_INSTALLED = "AEGIS_SSH_INSTALLED"
    const val MARKER_STARTED = "AEGIS_SSH_STARTED"
    const val MARKER_STOPPED = "AEGIS_SSH_STOPPED"
    const val MARKER_KEYS_SYNCED = "AEGIS_SSH_KEYS_SYNCED"

    const val MANAGED_KEYS_BEGIN = "# --- BEGIN AEGISBOX MANAGED KEYS ---"
    const val MANAGED_KEYS_END = "# --- END AEGISBOX MANAGED KEYS ---"
    const val HOST_KEY_PATH = "/home/aegis/.config/aegis-ssh/dropbear_ed25519_host_key"

    private const val SAFE_PATH =
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/run/aegis/bin"

    /**
     * Lane B script installing Dropbear + SFTP server across Alpine, Debian/Ubuntu, Arch, and
     * custom SAF rootfs via runtime PM detection, plus `/usr/libexec/sftp-server` self-healing symlink.
     */
    fun buildInstallScript(distroId: String = ""): String {
        val hint = distroId.trim().lowercase()
        val preferApk = hint == DistroMirrorCatalog.DISTRO_ALPINE
        val preferApt = hint == DistroMirrorCatalog.DISTRO_UBUNTU ||
            hint == DistroMirrorCatalog.DISTRO_DEBIAN_12 ||
            hint == DistroMirrorCatalog.DISTRO_DEBIAN_13
        val preferPacman = hint == DistroMirrorCatalog.DISTRO_ARCH

        return buildString {
            appendLine("set -e")
            appendLine("export PATH=\"$SAFE_PATH\"")
            when {
                preferApk -> appendApkBranch("if")
                preferApt -> appendAptBranch("if")
                preferPacman -> appendPacmanBranch("if")
                else -> appendApkBranch("if")
            }
            if (!preferApk && (preferApt || preferPacman)) appendApkBranch("elif")
            if (!preferApt) appendAptBranch("elif")
            if (!preferPacman) appendPacmanBranch("elif")
            appendLine("else")
            appendLine("  echo '$MARKER_UNSUPPORTED_PM' >&2")
            appendLine("  exit $EXIT_UNSUPPORTED_PM")
            appendLine("fi")
            appendLine("mkdir -p /usr/libexec")
            appendLine("if [ ! -e /usr/libexec/sftp-server ]; then")
            appendLine("  if [ -x /usr/lib/openssh/sftp-server ]; then")
            appendLine("    ln -s /usr/lib/openssh/sftp-server /usr/libexec/sftp-server")
            appendLine("  elif [ -x /usr/lib/ssh/sftp-server ]; then")
            appendLine("    ln -s /usr/lib/ssh/sftp-server /usr/libexec/sftp-server")
            appendLine("  fi")
            appendLine("fi")
            appendLine("if [ ! -e /usr/bin/sudo ] && [ -x /run/aegis/bin/aegis-sudo ]; then")
            appendLine("  ln -s /run/aegis/bin/aegis-sudo /usr/bin/sudo 2>/dev/null || true")
            appendLine("fi")
            appendLine("command -v dropbear >/dev/null 2>&1")
            appendLine("command -v dropbearkey >/dev/null 2>&1")
            appendLine("echo '$MARKER_INSTALLED'")
        }.trimEnd()
    }

    private fun StringBuilder.appendApkBranch(keyword: String) {
        appendLine("$keyword command -v apk >/dev/null 2>&1; then")
        appendLine("  apk add --no-cache dropbear dropbear-scp openssh-sftp-server")
    }

    private fun StringBuilder.appendAptBranch(keyword: String) {
        appendLine("$keyword command -v apt-get >/dev/null 2>&1; then")
        appendLine("  export DEBIAN_FRONTEND=noninteractive")
        appendLine("  if [ ! -x /usr/sbin/policy-rc.d ]; then")
        appendLine("    mkdir -p /usr/sbin && printf '#!/bin/sh\\nexit 101\\n' > /usr/sbin/policy-rc.d && chmod 755 /usr/sbin/policy-rc.d")
        appendLine("  fi")
        appendLine("  DEBIAN_FRONTEND=noninteractive apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends dropbear-bin openssh-sftp-server")
        appendLine("  apt-get clean >/dev/null 2>&1 || true")
    }

    private fun StringBuilder.appendPacmanBranch(keyword: String) {
        appendLine("$keyword command -v pacman >/dev/null 2>&1; then")
        appendLine("  if [ -f /var/lib/pacman/db.lck ] && ! grep -qx 'pacman' /proc/[0-9]*/comm 2>/dev/null; then")
        appendLine("    rm -f /var/lib/pacman/db.lck")
        appendLine("  fi")
        appendLine("  pacman -Sy --noconfirm --needed dropbear && (pacman -S --noconfirm --needed openssh || true)")
    }

    /**
     * Lane A atomic `/home/aegis/.ssh/authorized_keys` sync script.
     * Re-validates every public key via [SshKeyTools.sanitizeAuthorizedKeys] before emission,
     * preserves user-added lines outside managed markers, and writes via single-quoted heredoc + `mktemp` + `mv -f`.
     */
    fun buildSyncAuthorizedKeysScript(authorizedKeys: List<String>): String {
        val validKeys = SshKeyTools.sanitizeAuthorizedKeys(authorizedKeys)
        return buildString {
            appendLine("set -e")
            appendLine("export PATH=\"$SAFE_PATH\"")
            appendLine("HOME_DIR=\"/home/aegis\"")
            appendLine("chmod go-w \"\$HOME_DIR\" 2>/dev/null || true")
            appendLine("SSH_DIR=\"\$HOME_DIR/.ssh\"")
            appendLine("AK=\"\$SSH_DIR/authorized_keys\"")
            appendLine("mkdir -p \"\$SSH_DIR\"")
            appendLine("chmod 700 \"\$SSH_DIR\"")
            appendLine("TMP=\$(mktemp \"\$SSH_DIR/authorized_keys.aegis.XXXXXX\" 2>/dev/null || echo \"\$SSH_DIR/authorized_keys.aegis.tmp.\$\$\")")
            appendLine("trap 'rm -f \"\$TMP\"' EXIT")
            appendLine("if [ -f \"\$AK\" ]; then")
            appendLine("  awk -v b='$MANAGED_KEYS_BEGIN' -v e='$MANAGED_KEYS_END' '")
            appendLine("    \$0 == b { skip=1; next }")
            appendLine("    \$0 == e { skip=0; next }")
            appendLine("    !skip { print }")
            appendLine("  ' \"\$AK\" > \"\$TMP\"")
            appendLine("else")
            appendLine("  : > \"\$TMP\"")
            appendLine("fi")
            if (validKeys.isNotEmpty()) {
                appendLine("cat <<'AEGIS_EOF' >> \"\$TMP\"")
                appendLine(MANAGED_KEYS_BEGIN)
                validKeys.forEach(::appendLine)
                appendLine(MANAGED_KEYS_END)
                appendLine("AEGIS_EOF")
            }
            appendLine("chmod 600 \"\$TMP\"")
            appendLine("mv -f \"\$TMP\" \"\$AK\"")
            appendLine("trap - EXIT")
            appendLine("echo '$MARKER_KEYS_SYNCED'")
        }.trimEnd()
    }

    /**
     * Lane A Dropbear launcher script. Returns `null` if [authorizedKeys] has no valid public keys!
     * Clears `AEGIS_AUDIO_TOKEN` & `AEGIS_SUDO_TOKEN`, ensures persistent ed25519 host key,
     * stops any prior managed Dropbear PID cleanly, and launches Dropbear with EOF-safe redirection.
     * When [inPrivateNetNs] is `true`, Dropbear always binds `127.0.0.1:<port>` inside the isolated
     * container NetNS while `aegisd` owns host `127.0.0.1:<port>` or `0.0.0.0:<port>` via `published_ports`.
     */
    fun buildStartDropbearScript(
        instanceId: Int,
        port: Int,
        bindLan: Boolean,
        authorizedKeys: List<String>,
        inPrivateNetNs: Boolean = false,
    ): String? {
        val validKeys = SshKeyTools.sanitizeAuthorizedKeys(authorizedKeys)
        if (validKeys.isEmpty()) return null
        val safePort = SshKeyTools.resolveEffectivePort(instanceId, port)
        val bind = if (bindLan && !inPrivateNetNs) "0.0.0.0" else "127.0.0.1"

        return buildString {
            appendLine("set -e")
            appendLine("export PATH=\"$SAFE_PATH\"")
            appendLine("unset AEGIS_AUDIO_TOKEN AEGIS_SUDO_TOKEN")
            appendLine("command -v dropbear >/dev/null 2>&1 && command -v dropbearkey >/dev/null 2>&1 || { echo 'dropbear not installed' >&2; exit 127; }")
            appendLine("chmod go-w /home/aegis 2>/dev/null || true")
            appendLine("[ -s /home/aegis/.ssh/authorized_keys ] || { echo 'no authorized_keys configured' >&2; exit 2; }")
            appendLine("KEY_DIR=\"/home/aegis/.config/aegis-ssh\"")
            appendLine("HOST_KEY=\"$HOST_KEY_PATH\"")
            appendLine("mkdir -p -m 700 \"\$KEY_DIR\" && chmod 700 \"\$KEY_DIR\"")
            appendLine("if [ ! -s \"\$HOST_KEY\" ]; then")
            appendLine("  rm -f \"\$HOST_KEY\"")
            appendLine("  dropbearkey -t ed25519 -f \"\$HOST_KEY\" >/dev/null 2>&1 && chmod 600 \"\$HOST_KEY\"")
            appendLine("fi")
            appendRunDirSnippet()
            appendLine("PID_FILE=\"\$RUN_DIR/aegis-dropbear.pid\"")
            appendLine("LOG_FILE=\"\$RUN_DIR/aegis-dropbear.log\"")
            appendStopExistingSnippet()
            appendLine("BIND='$bind'")
            appendLine("PORT='$safePort'")
            appendLine(": > \"\$LOG_FILE\" && chmod 600 \"\$LOG_FILE\" 2>/dev/null || true")
            appendLine("if command -v setsid >/dev/null 2>&1; then")
            appendLine("  nohup setsid dropbear -F -E -r \"\$HOST_KEY\" -w -s -e -K 30 -p \"\$BIND:\$PORT\" -P \"\$PID_FILE\" </dev/null >\"\$LOG_FILE\" 2>&1 &")
            appendLine("else")
            appendLine("  nohup dropbear -F -E -r \"\$HOST_KEY\" -w -s -e -K 30 -p \"\$BIND:\$PORT\" -P \"\$PID_FILE\" </dev/null >\"\$LOG_FILE\" 2>&1 &")
            appendLine("fi")
            appendLine("newpid=\$!")
            appendLine("sleep 0.25")
            appendLine("livepid=\"\"")
            appendLine("if [ -f \"\$PID_FILE\" ]; then")
            appendLine("  cand=\$(cat \"\$PID_FILE\" 2>/dev/null || true)")
            appendLine("  case \"\$cand\" in ''|*[!0-9]*) cand=\"\" ;; esac")
            appendLine("  if [ -n \"\$cand\" ] && [ \"\$cand\" -gt 1 ] && kill -0 \"\$cand\" 2>/dev/null; then livepid=\"\$cand\"; fi")
            appendLine("fi")
            appendLine("if [ -z \"\$livepid\" ] && kill -0 \"\$newpid\" 2>/dev/null; then")
            appendLine("  livepid=\"\$newpid\"")
            appendLine("  echo \"\$newpid\" > \"\$PID_FILE\"")
            appendLine("fi")
            appendLine("if [ -z \"\$livepid\" ]; then")
            appendLine("  tail -n 12 \"\$LOG_FILE\" 2>/dev/null >&2 || true")
            appendLine("  exit 1")
            appendLine("fi")
            appendLine("echo \"$MARKER_STARTED pid=\$livepid bind=\$BIND port=\$PORT\"")
        }.trimEnd()
    }

    /** Fast Lane A probe reporting Dropbear installation state, liveness, PID, and PM. */
    fun buildProbeScript(): String = buildString {
        appendLine("export PATH=\"$SAFE_PATH\"")
        appendLine("installed=0")
        appendLine("if command -v dropbear >/dev/null 2>&1 && command -v dropbearkey >/dev/null 2>&1; then installed=1; fi")
        appendRunDirSnippet(createIfMissing = false)
        appendLine("PID_FILE=\"\$RUN_DIR/aegis-dropbear.pid\"")
        appendLine("running=0")
        appendLine("pid=\"\"")
        appendLine("if [ -f \"\$PID_FILE\" ]; then")
        appendLine("  cand=\$(cat \"\$PID_FILE\" 2>/dev/null || true)")
        appendLine("  case \"\$cand\" in ''|*[!0-9]*) cand=\"\" ;; esac")
        appendLine("  if [ -n \"\$cand\" ] && [ \"\$cand\" -gt 1 ] && kill -0 \"\$cand\" 2>/dev/null && [ -r \"/proc/\$cand/comm\" ] && grep -qi 'dropbear' \"/proc/\$cand/comm\" 2>/dev/null; then")
        appendLine("    running=1")
        appendLine("    pid=\"\$cand\"")
        appendLine("  fi")
        appendLine("fi")
        appendLine("pm=\"unknown\"")
        appendLine("if command -v apk >/dev/null 2>&1; then pm=\"apk\"")
        appendLine("elif command -v apt-get >/dev/null 2>&1; then pm=\"apt\"")
        appendLine("elif command -v pacman >/dev/null 2>&1; then pm=\"pacman\"")
        appendLine("fi")
        appendLine("echo \"installed=\$installed\"")
        appendLine("echo \"running=\$running\"")
        appendLine("echo \"pid=\$pid\"")
        appendLine("echo \"pm=\$pm\"")
    }.trimEnd()

    fun parseProbeOutput(stdout: String): GuestSshProbe {
        var installed = false
        var running = false
        var pid: Int? = null
        var pm = "unknown"
        for (raw in stdout.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("installed=") -> installed = line.removePrefix("installed=").trim() == "1"
                line.startsWith("running=") -> running = line.removePrefix("running=").trim() == "1"
                line.startsWith("pid=") -> pid = line.removePrefix("pid=").trim().toIntOrNull()?.takeIf { it > 1 }
                line.startsWith("pm=") -> pm = line.removePrefix("pm=").trim().ifBlank { "unknown" }
            }
        }
        return GuestSshProbe(installed = installed, running = running, pid = pid, packageManager = pm)
    }

    /** Lane A stop script verifying `/proc/$pid/comm` contains `dropbear` before signaling. */
    fun buildStopScript(): String = buildString {
        appendLine("export PATH=\"$SAFE_PATH\"")
        appendRunDirSnippet(createIfMissing = false)
        appendLine("PID_FILE=\"\$RUN_DIR/aegis-dropbear.pid\"")
        appendStopExistingSnippet()
        appendLine("echo '$MARKER_STOPPED'")
    }.trimEnd()

    fun usbForwardCommand(port: Int): String =
        "adb forward tcp:$port tcp:$port && ssh -p $port aegis@127.0.0.1"

    fun localCommand(port: Int): String =
        "ssh -p $port aegis@127.0.0.1"

    fun lanCommand(port: Int): String =
        "ssh -p $port aegis@<PHONE_IP>"

    private fun StringBuilder.appendRunDirSnippet(createIfMissing: Boolean = true) {
        appendLine("RUN_DIR=\"\${XDG_RUNTIME_DIR:-}\"")
        appendLine("if [ -z \"\$RUN_DIR\" ] || [ ! -d \"\$RUN_DIR\" ] || [ ! -w \"\$RUN_DIR\" ]; then")
        appendLine("  RUN_DIR=\"/tmp/aegis-ssh-uid-\$(id -u)\"")
        if (createIfMissing) {
            appendLine("  mkdir -p -m 700 \"\$RUN_DIR\" && chmod 700 \"\$RUN_DIR\"")
        }
        appendLine("fi")
    }

    private fun StringBuilder.appendStopExistingSnippet() {
        appendLine("if [ -f \"\$PID_FILE\" ]; then")
        appendLine("  oldpid=\$(cat \"\$PID_FILE\" 2>/dev/null || true)")
        appendLine("  case \"\$oldpid\" in ''|*[!0-9]*) oldpid=\"\" ;; esac")
        appendLine("  if [ -n \"\$oldpid\" ] && [ \"\$oldpid\" -gt 1 ] && [ -r \"/proc/\$oldpid/comm\" ] && grep -qi 'dropbear' \"/proc/\$oldpid/comm\" 2>/dev/null; then")
        appendLine("    kill -TERM -\"\$oldpid\" 2>/dev/null || kill -TERM \"\$oldpid\" 2>/dev/null || true")
        appendLine("    for _w in 1 2 3 4 5; do")
        appendLine("      kill -0 \"\$oldpid\" 2>/dev/null || break")
        appendLine("      sleep 0.1")
        appendLine("    done")
        appendLine("    kill -KILL -\"\$oldpid\" 2>/dev/null || kill -KILL \"\$oldpid\" 2>/dev/null || true")
        appendLine("  fi")
        appendLine("  rm -f \"\$PID_FILE\"")
        appendLine("fi")
    }
}
