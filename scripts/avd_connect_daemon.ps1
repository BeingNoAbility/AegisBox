param(
    [string]$Serial = "emulator-5554",
    [string]$Pkg = "io.github.beingnoability.aegisbox.github.debug"
)
$ErrorActionPreference = 'Stop'

$script = @"
set -e
PKG=$Pkg
UID_APP=`$(stat -c %u /data/user/0/`$PKG)
NATDIR=`$(dumpsys package `$PKG | grep -m1 'legacyNativeLibraryDir=' | sed 's/.*legacyNativeLibraryDir=//;s/ .*//')
if [ -d "`$NATDIR/x86_64" ]; then
  BIN="`$NATDIR/x86_64/libaegisd.so"
elif [ -d "`$NATDIR/arm64" ]; then
  BIN="`$NATDIR/arm64/libaegisd.so"
else
  BIN="`$NATDIR/libaegisd.so"
fi
SOCK="/data/user/0/`$PKG/cache/run/ctrl.sock"
TOK="/data/user/0/`$PKG/cache/run/.avd_session_token"
if [ ! -f "`$TOK" ]; then
  echo "ERROR: `$TOK not found (tap Connect Daemon in App first)" >&2
  exit 1
fi
su 0 sh -c "cat '`$TOK' | '`$BIN' --app-uid `$UID_APP --pkg `$PKG --ctrl-sock '`$SOCK' --dns-port 0 --token-stdin --daemonize"
sleep 1
ps -AZ | grep libaegisd || true
"@ -replace "`r`n", "`n"

$b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($script))
adb -s $Serial shell "echo '$b64' | base64 -d | su 0 sh"
