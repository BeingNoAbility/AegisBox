param(
    [string]$Serial = "emulator-5554",
    [string]$TierLabel = "L1-Android13",
    [ValidateSet('github', 'standard')]
    [string]$Flavor = "github",
    [string]$Pkg = "",
    [string]$KeepCrossPageImg = "",
    [string]$ReuseCrossPageImg = "",
    [string]$KeepAbox = "",
    [string]$ImportAbox = "",
    [switch]$IncludeRebootTest
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $Pkg) {
    $Pkg = if ($Flavor -eq 'github') { 'io.github.beingnoability.aegisbox.github.debug' } else { 'io.github.beingnoability.aegisbox.debug' }
}
$apk = Join-Path $root "android\app\build\outputs\apk\$Flavor\debug\app-$Flavor-debug.apk"
$redteamBin = Join-Path $root 'runtime\target\x86_64-linux-android\release\aegis-redteam'
$alpineTar = Join-Path $env:TEMP 'alpine-minirootfs-3.21.3-x86_64.tar.gz'

function Invoke-AdbRootScript([string]$ShCode) {
    $clean = $ShCode -replace "`r`n", "`n"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($clean))
    $out = adb -s $Serial shell "echo '$b64' | base64 -d | su 0 sh"
    if ($LASTEXITCODE -ne 0) {
        throw "ADB root script failed (exit=$LASTEXITCODE):`n$($out -join "`n")"
    }
    return $out
}

function Invoke-AdbUserScript([string]$ShCode) {
    $clean = $ShCode -replace "`r`n", "`n"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($clean))
    return adb -s $Serial shell "echo '$b64' | base64 -d | sh"
}

Write-Host "================================================================" -ForegroundColor Cyan
Write-Host "  AegisBox 12-Item Red-Team Suite :: $TierLabel ($Serial)" -ForegroundColor Cyan
Write-Host "================================================================" -ForegroundColor Cyan

# 1. Preconditions: SELinux Enforcing + baseline snapshots
$pre = Invoke-AdbRootScript @'
set -e
pkill -9 -f libaegis_xlorie.so 2>/dev/null || true
pkill -9 -f libaegis_presenter.so 2>/dev/null || true
pkill -9 -f libaegis_virgl.so 2>/dev/null || true
pkill -9 -f libaegisd.so 2>/dev/null || true
for d in /sys/fs/cgroup/aegis/inst_* /sys/fs/cgroup/aegis/helpers_* /sys/fs/cgroup/aegis/supervisor; do
  [ -f "$d/cgroup.kill" ] && echo 1 > "$d/cgroup.kill" 2>/dev/null || true
done
sleep 1
rmdir /sys/fs/cgroup/aegis/inst_* /sys/fs/cgroup/aegis/helpers_* /sys/fs/cgroup/aegis/supervisor /sys/fs/cgroup/aegis 2>/dev/null || true
echo "KERNEL=$(uname -r)"
echo "ARCH=$(uname -m)"
echo "PAGESIZE=$(getconf PAGESIZE)"
echo "ENFORCE=$(getenforce)"
test "$(getenforce)" = "Enforcing"
dmesg -C || true
logcat -c || true
ls -la /data/adb 2>/dev/null || echo "NO_DATA_ADB"
'@
$pre | ForEach-Object { Write-Host "  $_" }
$isX6416k = (($pre -join "`n") -match 'ARCH=x86_64') -and (($pre -join "`n") -match 'PAGESIZE=16384')

# 2. Install fresh APK & push redteam runner + alpine tarball
adb -s $Serial uninstall $Pkg 2>$null | Out-Null
adb -s $Serial install $apk | Out-Null
adb -s $Serial shell pm grant $Pkg android.permission.POST_NOTIFICATIONS 2>$null | Out-Null

adb -s $Serial push $redteamBin /data/local/tmp/aegis-redteam | Out-Null
if ($isX6416k) {
    Write-Host ">>> x86_64 16KB AVD detected: building 16KB-aligned guest rootfs & non-conflicting /bin16k overlay..." -ForegroundColor Yellow
    Invoke-AdbRootScript @'
set -e
build_16k_tree() {
  local S="$1"
  local BDIR="$2"
  rm -rf "$S"
  mkdir -p "$S/$BDIR" "$S/etc" "$S/system/bin" "$S/system/lib64" "$S/usr/local/bin" "$S/tmp" "$S/home" "$S/var"
  cp /system/bin/sh "$S/$BDIR/sh"
  cp /system/bin/toybox "$S/$BDIR/toybox"
  cp /apex/com.android.runtime/bin/linker64 "$S/system/bin/linker64"
  cp /apex/com.android.runtime/lib64/bionic/libc.so "$S/system/lib64/"
  cp /apex/com.android.runtime/lib64/bionic/libm.so "$S/system/lib64/"
  cp /apex/com.android.runtime/lib64/bionic/libdl.so "$S/system/lib64/"
  for lib in libcrypto.so liblog.so libselinux.so libz.so libpcre2.so libpackagelistparser.so libc++.so; do
    [ -f "/system/lib64/$lib" ] && cp "/system/lib64/$lib" "$S/system/lib64/" || true
  done
  for cmd in id ls dd rm cat wc kill sleep mknod mount reboot insmod test echo grep mkdir touch head tail true false env ln stat chmod printf; do
    ln -sf toybox "$S/$BDIR/$cmd"
  done
}
# 1. Full fresh 16KB rootfs (for RT7/RT1 fresh image & Test #9 live App)
build_16k_tree /data/local/tmp/r16k_full bin
printf "root:x:0:0:root:/root:/bin/sh\n" > /data/local/tmp/r16k_full/etc/passwd
printf "root:x:0:\n" > /data/local/tmp/r16k_full/etc/group
tar -czf /data/local/tmp/alpine.tar.gz -C /data/local/tmp/r16k_full .
rm -rf /data/local/tmp/r16k_full

# 2. Non-conflicting /usr/local/bin overlay (first in PATH, leaves 4KB Alpine /bin & /etc intact on 16KB kernel!)
build_16k_tree /data/local/tmp/r16k_ov usr/local/bin
tar -czf /data/local/tmp/overlay16k.tar.gz -C /data/local/tmp/r16k_ov usr system
rm -rf /data/local/tmp/r16k_ov
'@ | Out-Null
} else {
    adb -s $Serial push $alpineTar /data/local/tmp/alpine.tar.gz | Out-Null
}
if ($ReuseCrossPageImg -and (Test-Path $ReuseCrossPageImg)) {
    Write-Host ">>> Pushing 4KB-created ext4 -b 4096 image for 16KB cross-page portability test..."
    adb -s $Serial push $ReuseCrossPageImg /data/local/tmp/crosspage.img | Out-Null
}
if ($ImportAbox -and (Test-Path $ImportAbox)) {
    Write-Host ">>> Pushing 4KB-exported .abox sparse zstd backup for 16KB live migration test..."
    adb -s $Serial push $ImportAbox /data/local/tmp/migrate_4k.abox | Out-Null
}

# 3. Execute Tests #1-#7 (+ #12 cross-page portability & M3 .abox) using the ACTUAL APK's nativeLibraryDir binaries!
$extraFlags = ""
if ($KeepCrossPageImg) { $extraFlags += " --keep-img /data/local/tmp/saved_crosspage.img" }
if ($KeepAbox) { $extraFlags += " --keep-abox /data/local/tmp/saved_4k.abox" }
if ($ReuseCrossPageImg -and (Test-Path $ReuseCrossPageImg)) {
    $extraFlags += " --reuse-img /data/local/tmp/crosspage.img"
    if ($isX6416k) { $extraFlags += " --overlay-tar /data/local/tmp/overlay16k.tar.gz --shell /usr/local/bin/sh" }
}
if ($ImportAbox -and (Test-Path $ImportAbox)) {
    $extraFlags += " --import-abox /data/local/tmp/migrate_4k.abox"
}

$rtOut = Invoke-AdbRootScript @"
set -e
chmod 755 /data/local/tmp/aegis-redteam
NATDIR=`$(dumpsys package $Pkg | grep -m1 'legacyNativeLibraryDir=' | sed 's/.*legacyNativeLibraryDir=//;s/ .*//')
if [ -d "`$NATDIR/x86_64" ]; then HDIR="`$NATDIR/x86_64"; else HDIR="`$NATDIR"; fi
echo "Using APK nativeLibraryDir: `$HDIR"
/data/local/tmp/aegis-redteam \
  --pkg "$Pkg" \
  --aegisd "`$HDIR/libaegisd.so" \
  --helper-dir "`$HDIR" \
  --tar /data/local/tmp/alpine.tar.gz \
  --work-dir /data/local/tmp/aegis_rt $extraFlags
"@
$rtOut | ForEach-Object { Write-Host "  $_" }

if ($KeepCrossPageImg) {
    adb -s $Serial pull /data/local/tmp/saved_crosspage.img $KeepCrossPageImg | Out-Null
    Invoke-AdbRootScript 'rm -f /data/local/tmp/saved_crosspage.img' | Out-Null
    Write-Host "  [PASS] Saved 4KB ext4 -b 4096 image to $KeepCrossPageImg" -ForegroundColor Green
}
if ($KeepAbox) {
    adb -s $Serial pull /data/local/tmp/saved_4k.abox $KeepAbox | Out-Null
    Invoke-AdbRootScript 'rm -f /data/local/tmp/saved_4k.abox' | Out-Null
    Write-Host "  [PASS] Saved 4KB .abox sparse zstd backup to $KeepAbox" -ForegroundColor Green
}

# Clean up temporary redteam harness & root-owned redteam lock before testing real App Upgrade vs Forced Uninstall!
Invoke-AdbRootScript "rm -rf /data/local/tmp/aegis-redteam /data/local/tmp/crosspage.img /data/local/tmp/migrate_4k.abox /data/local/tmp/overlay16k.tar.gz /data/local/tmp/aegis_rt /data/user/0/$Pkg/files/vault" | Out-Null

# 4. Real Unprivileged App <-> aegisd Upgrade vs Forced Uninstall WHILE RUNNING (Test #9)
Write-Host ">>> Running Test #9 (Live App: APK Upgrade preservation vs Forced Uninstall while running)..." -ForegroundColor Yellow

# Launch App, tap Connect Daemon, connect aegisd, deploy Quick Alpine, tap Start!
Invoke-AdbUserScript @"
input keyevent 224
wm dismiss-keyguard
am start -W -n $Pkg/io.github.beingnoability.aegisbox.MainActivity
"@ | Out-Null
Start-Sleep -Seconds 2

function Get-UiXmlLocal {
    adb -s $Serial shell uiautomator dump /data/local/tmp/ui.xml | Out-Null
    return [xml]((adb -s $Serial shell cat /data/local/tmp/ui.xml) -join "`n")
}
function Tap-UiText([string]$Text) {
    $x = Get-UiXmlLocal
    $n = $x.SelectNodes("//node[@text='$Text']") | Select-Object -First 1
    if (-not $n) { throw "UI text '$Text' not found on $Serial" }
    if ($n.bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
        $cx = [int](([int]$Matches[1]+[int]$Matches[3])/2)
        $cy = [int](([int]$Matches[2]+[int]$Matches[4])/2)
        adb -s $Serial shell input tap $cx $cy
    }
}

Tap-UiText "Connect Daemon"
Start-Sleep -Seconds 2
& (Join-Path $root 'scripts\avd_connect_daemon.ps1') -Serial $Serial -Pkg $Pkg | Out-Null
Start-Sleep -Seconds 2

# Pre-seed real SHA-256-verified Alpine 3.21.3 tarball into App vault cache (aegis-init is 16KB static Bionic, so it runs on both 4KB and 16KB!)
adb -s $Serial push $alpineTar /data/local/tmp/alpine_real.tar.gz | Out-Null
$appUid = (Invoke-AdbRootScript "stat -c %u /data/user/0/$Pkg") | Select-Object -First 1
Invoke-AdbRootScript @"
set -e
mkdir -p /data/user/0/$Pkg/files/vault/cache
cp /data/local/tmp/alpine_real.tar.gz /data/user/0/$Pkg/files/vault/cache/alpine-minirootfs-3.21.3-x86_64.tar.gz
chown -R ${appUid}:${appUid} /data/user/0/$Pkg/files/vault/cache
chcon -R --reference=/data/user/0/$Pkg/files /data/user/0/$Pkg/files/vault/cache 2>/dev/null || true
rm -f /data/local/tmp/alpine.tar.gz /data/local/tmp/alpine_real.tar.gz
"@ | Out-Null

Tap-UiText "Quick Alpine"
Start-Sleep -Seconds 6
Tap-UiText "Start"
Start-Sleep -Seconds 3
# Open Desktop tab so live libaegis_presenter.so + libaegis_xlorie.so launch in helpers_1!
Tap-UiText "Desktop"
Start-Sleep -Seconds 3

$beforeUpgrade = Invoke-AdbRootScript @'
DPID=$(pgrep -f libaegisd.so | head -n1)
CPID=$(head -n1 /sys/fs/cgroup/aegis/inst_1/cgroup.procs 2>/dev/null || true)
XPID=$(pgrep -f libaegis_xlorie.so | head -n1 || true)
echo "DPID=$DPID CPID=$CPID XPID=$XPID"
test -n "$DPID" && test -n "$CPID" && test -n "$XPID"
'@
Write-Host "  Before APK upgrade (with live Xlorie): $($beforeUpgrade -join ' ')"

# Test #9a: Upgrade install (`adb install -r`) MUST NOT kill running container or live Xlorie!
adb -s $Serial install -r $apk | Out-Null
Start-Sleep -Seconds 3
$afterUpgrade = Invoke-AdbRootScript @'
DPID=$(pgrep -f libaegisd.so | head -n1)
CPID=$(head -n1 /sys/fs/cgroup/aegis/inst_1/cgroup.procs 2>/dev/null || true)
XPID=$(pgrep -f libaegis_xlorie.so | head -n1 || true)
echo "DPID=$DPID CPID=$CPID XPID=$XPID"
'@
Write-Host "  After  APK upgrade (with live Xlorie): $($afterUpgrade -join ' ')"
if (($beforeUpgrade -join '') -ne ($afterUpgrade -join '')) {
    throw "RT9a FAILED: APK upgrade killed/changed running container or Xlorie! Before='$beforeUpgrade' After='$afterUpgrade'"
}
Write-Host "  [PASS] RT9a-UpgradePreservesRunningContainerAndXlorie: $($afterUpgrade -join ' ')" -ForegroundColor Green

# Optional Test #10: Simulated hard reboot (`adb reboot`)
if ($IncludeRebootTest) {
    Write-Host ">>> Running Test #10 (Simulated hard power loss via adb reboot while container running)..." -ForegroundColor Yellow
    adb -s $Serial reboot
    Start-Sleep -Seconds 4
    adb -s $Serial wait-for-device
    Invoke-AdbUserScript 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done; sleep 2; input keyevent 224; wm dismiss-keyguard' | Out-Null
    $postReboot = Invoke-AdbRootScript @'
set -e
test ! -d /sys/fs/cgroup/aegis
test -z "$(pgrep -f libaegisd.so || true)"
test -z "$(pgrep -f libaegis_xlorie.so || true)"
grep -iE 'aegis|newroot' /proc/mounts && exit 1 || true
echo "POST_REBOOT_ZERO_RESIDUE_OK"
'@
    Write-Host "  [PASS] RT10-HardRebootZeroResidue: $($postReboot -join ' ')" -ForegroundColor Green

    # Re-launch App & restart container + Desktop Xlorie so Test #9b tests forced uninstall WHILE RUNNING!
    Invoke-AdbUserScript "am start -W -n $Pkg/io.github.beingnoability.aegisbox.MainActivity" | Out-Null
    Start-Sleep -Seconds 2
    Tap-UiText "Connect Daemon"
    Start-Sleep -Seconds 2
    & (Join-Path $root 'scripts\avd_connect_daemon.ps1') -Serial $Serial -Pkg $Pkg | Out-Null
    Start-Sleep -Seconds 2
    Tap-UiText "Start"
    Start-Sleep -Seconds 3
    Tap-UiText "Desktop"
    Start-Sleep -Seconds 3
}

# Test #9b: Forced `adb uninstall $Pkg` WHILE CONTAINER & XLORIE ARE ACTIVELY RUNNING!
Write-Host ">>> Running Test #9b (Forced adb uninstall WHILE container & Xlorie are actively running)..." -ForegroundColor Yellow
adb -s $Serial uninstall $Pkg | Out-Null
Start-Sleep -Seconds 3

$postUninstall = Invoke-AdbRootScript @"
set -e
FAIL=0
if pgrep -f libaegisd.so >/dev/null 2>&1; then echo "LEAK: libaegisd still alive"; FAIL=1; fi
if pgrep -f libaegis_xlorie.so >/dev/null 2>&1; then echo "LEAK: libaegis_xlorie still alive"; FAIL=1; fi
if pgrep -f libaegis_presenter.so >/dev/null 2>&1; then echo "LEAK: libaegis_presenter still alive"; FAIL=1; fi
if pgrep -f libaegis_virgl.so >/dev/null 2>&1; then echo "LEAK: libaegis_virgl still alive"; FAIL=1; fi
if pgrep -f aegis-init >/dev/null 2>&1; then echo "LEAK: aegis-init still alive"; FAIL=1; fi
if [ -d /sys/fs/cgroup/aegis ]; then echo "LEAK: /sys/fs/cgroup/aegis exists"; FAIL=1; fi
for d in /dev/cpuset/aegis /dev/memcg/aegis /dev/cpuctl/aegis; do
  if [ -d "`$d" ]; then echo "LEAK: `$d exists"; FAIL=1; fi
done
if [ -d /data/user/0/$Pkg ]; then echo "LEAK: /data/user/0/$Pkg exists"; FAIL=1; fi
if grep -iE 'aegis|newroot' /proc/mounts >/dev/null 2>&1; then echo "LEAK: /proc/mounts residue"; FAIL=1; fi
if [ -d /data/adb/modules ]; then
  if ls /data/adb/modules 2>/dev/null | grep -i aegis >/dev/null 2>&1; then echo "LEAK: /data/adb/modules"; FAIL=1; fi
fi
# Check loop devices for any backing_file referencing $Pkg
for bf in /sys/block/loop*/loop/backing_file; do
  if [ -r "`$bf" ] && grep -q '$Pkg' "`$bf" 2>/dev/null; then
    echo "LEAK: loop backing_file `$bf -> `$(cat "`$bf")"
    FAIL=1
  fi
done
if [ "`$FAIL" -ne 0 ]; then exit 1; fi
echo "TRACELESS_UNINSTALL_100PCT_VERIFIED"
"@
Write-Host "  [PASS] RT8+RT9b-TracelessUninstallWhileRunning: $($postUninstall -join ' ')" -ForegroundColor Green

# Test #11: Zero SELinux AVC denials attributable to AegisBox (check BOTH dmesg AND logcat -d)!
$avcs = Invoke-AdbRootScript @'
DMESG_AVC=$(dmesg | grep 'avc: denied' | grep -iE 'aegis|rootfs\.img|delta\.img|ctrl\.sock|display\.sock|pulse\.sock|virgl\.sock|dmabuf\.sock|backup_|pty_|sudo\.sock|presenter|virgl|xlorie|aegis_xlorie|sysvshm|Xvfb|X11|u:r:kernel:s0.*app_data_file' || true)
LOGCAT_AVC=$(logcat -d 2>/dev/null | grep 'avc: denied' | grep -iE 'aegis|rootfs\.img|delta\.img|ctrl\.sock|display\.sock|pulse\.sock|virgl\.sock|dmabuf\.sock|backup_|pty_|sudo\.sock|presenter|virgl|xlorie|aegis_xlorie|sysvshm|Xvfb|X11|u:r:kernel:s0.*app_data_file' || true)
if [ -n "$DMESG_AVC" ] || [ -n "$LOGCAT_AVC" ]; then
  [ -n "$DMESG_AVC" ] && echo "DMESG_AVC: $DMESG_AVC"
  [ -n "$LOGCAT_AVC" ] && echo "LOGCAT_AVC: $LOGCAT_AVC"
else
  echo "ZERO_AEGIS_AVCS"
fi
'@
$avcStr = ($avcs -join "`n").Trim()
if ($avcStr -ne "ZERO_AEGIS_AVCS") {
    throw "RT11 FAILED: SELinux AVC denials found:`n$avcStr"
}
Write-Host "  [PASS] RT11-ZeroSelinuxAvcDenials: $avcStr" -ForegroundColor Green
Write-Host "=== ALL RED-TEAM CHECKS PASSED FOR $TierLabel ===" -ForegroundColor Green
