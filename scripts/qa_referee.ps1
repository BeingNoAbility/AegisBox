<#
.SYNOPSIS
    AegisBox Silent White-Box Referee & Black-Box Wave Orchestrator (AVD-Only).

.DESCRIPTION
    Enforces strict AVD-only targeting (^emulator-\d+$), manages golden `qa_clean_base`
    snapshots and pre-seeded `/sdcard/Download/qa_samples/` user fixtures, prepares
    clean app/daemon states for black-box testers, performs zero-AVC / zero-crash /
    zero-residue / zero-code-leak audits with automatic P0-Blocker veto, and dispatches
    isolated `outside-of-project` Antigravity QA conversations (zero GEMINI.md / zero
    workspace leakage).

.NOTES
    NEVER run against a physical device. Refuses any Serial not matching ^emulator-\d+$.
#>
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("BakeSnapshot", "SaveSnapshot", "Prepare", "UpgradeApk", "Audit", "LaunchTester", "CheckTester", "ArchiveTester", "KillEmulators")]
    [string]$Phase,

    [string]$Serial = "emulator-5554",
    [string]$Pkg = "io.github.beingnoability.aegisbox.github.debug",
    [string]$ApkPath = "",
    [string]$RunTag = "qa_run",
    [string]$SnapshotName = "qa_clean_base",
    [ValidateSet("", "light", "dark")]
    [string]$NightMode = "",
    [ValidateSet("", "en-US", "zh-CN")]
    [string]$Locale = "",
    [string]$FontScale = "",
    [switch]$SkipConnectDaemon,
    [switch]$UseSnapshot,
    [switch]$SkipInstallApk,
    [switch]$ExpectUninstalled,
    [string]$ConversationId = "",
    [string]$Title = "AegisBox Black-Box QA",
    [string]$Model = "pro",
    [string]$PromptFile = "",
    [string[]]$Tags = @("aegisbox-qa")
)

$ErrorActionPreference = 'Stop'

$WorkspaceRoot = Split-Path -Parent $PSScriptRoot
if (-not $ApkPath) {
    $ApkPath = Join-Path $WorkspaceRoot "android\app\build\outputs\apk\github\debug\app-github-debug.apk"
}
$QaTempRoot = Join-Path $env:TEMP "aegis_qa"
$FixtureCacheDir = Join-Path $QaTempRoot "_fixtures"
$AuditRoot = Join-Path $QaTempRoot "_referee"
$RunAuditDir = Join-Path $AuditRoot $RunTag
$TesterWorkDir = Join-Path $QaTempRoot $RunTag

function Assert-EmulatorSerial {
    param([string]$TargetSerial)
    if ($TargetSerial -notmatch '^emulator-\d+$') {
        throw "REFUSED: Serial '$TargetSerial' does not match '^emulator-\d+$'. Physical devices are strictly forbidden in QA automation."
    }
}

function Invoke-Adb {
    param(
        [string]$TargetSerial,
        [string[]]$ArgsList,
        [switch]$AllowNonZero
    )
    Assert-EmulatorSerial -TargetSerial $TargetSerial
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & adb -s $TargetSerial @ArgsList 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    $text = ($out | ForEach-Object { $_.ToString() }) -join "`n"
    if (-not $AllowNonZero -and $code -ne 0) {
        throw "adb -s $TargetSerial $($ArgsList -join ' ') failed (exit $code): $($text.Trim())"
    }
    return $text
}

function Wait-EmulatorReady {
    param([string]$TargetSerial, [int]$TimeoutSec = 90)
    Assert-EmulatorSerial -TargetSerial $TargetSerial
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $boot = (Invoke-Adb -TargetSerial $TargetSerial -ArgsList @("shell", "getprop", "sys.boot_completed") -AllowNonZero).Trim()
        if ($boot -eq "1") {
            return
        }
        Start-Sleep -Seconds 2
    }
    throw "Timed out waiting for $TargetSerial sys.boot_completed=1"
}

function Ensure-QaFixtures {
    New-Item -ItemType Directory -Force -Path $FixtureCacheDir | Out-Null

    $helloPath = Join-Path $FixtureCacheDir "sample_hello.txt"
    if (-not (Test-Path $helloPath)) {
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllText($helloPath, "Hello AegisBox SAF File Exchange Test - 中文互传测试 2026`nLine 2: roundtrip verification OK.`n", $utf8NoBom)
    }

    $cnNotePath = Join-Path $FixtureCacheDir "note_中文.txt"
    if (-not (Test-Path $cnNotePath)) {
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllText($cnNotePath, "AegisBox 分享直投中文测试`n第二行：Hello UTF-8 & 12345`n第三行：多行校验通过`n", $utf8NoBom)
    }

    # Valid minimal 16x16 blue PNG (base64 pre-encoded)
    $pngPath = Join-Path $FixtureCacheDir "sample_photo.png"
    if (-not (Test-Path $pngPath)) {
        Add-Type -AssemblyName System.Drawing
        $bmp = New-Object System.Drawing.Bitmap(64, 64)
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        $g.Clear([System.Drawing.Color]::FromArgb(255, 32, 96, 192))
        $g.Dispose()
        $bmp.Save($pngPath, [System.Drawing.Imaging.ImageFormat]::Png)
        $bmp.Dispose()
    }

    $composePath = Join-Path $FixtureCacheDir "sample_compose.yaml"
    $composeText = @"
name: qa-demo
services:
  web:
    image: alpine:3.21
    command: ["sh", "-c", "mkdir -p /www && printf 'HTTP/1.1 200 OK\r\nContent-Length: 14\r\n\r\nAEGIS_POD_OK!\n' > /www/resp && while true; do nc -l -p 8080 -e cat /www/resp; done"]
    ports:
      - "127.0.0.1:18080:8080"
    healthcheck:
      test: ["CMD", "sh", "-c", "nc -z 127.0.0.1 8080"]
      interval: 5s
      timeout: 3s
      retries: 5
  worker:
    image: alpine:3.21
    command: ["sh", "-c", "echo WORKER_READY && sleep 3600"]
    depends_on:
      web:
        condition: service_healthy
    environment:
      - APP_MODE=qa
      - API_TOKEN=demo_secret_token_2026
"@ -replace "`r`n", "`n"
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($composePath, $composeText, $utf8NoBom)

    $brokenComposePath = Join-Path $FixtureCacheDir "broken_compose.yaml"
    $brokenText = @"
name: qa-invalid
services:
  bad:
    image: alpine:3.21
    privileged: true
    ports:
      - "80:80"
"@ -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($brokenComposePath, $brokenText, $utf8NoBom)

    $alpineTar = Join-Path $FixtureCacheDir "sample_alpine_rootfs.tar.gz"
    if (-not (Test-Path $alpineTar) -or (Get-Item $alpineTar).Length -lt 1000000) {
        Write-Host "[Referee] Downloading official Alpine 3.21.3 x86_64 minirootfs fixture..."
        $url = "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/x86_64/alpine-minirootfs-3.21.3-x86_64.tar.gz"
        Invoke-WebRequest -Uri $url -OutFile $alpineTar -UseBasicParsing
    }
}

function Capture-DeviceState {
    param([string]$TargetSerial, [string]$PkgName)
    $sh = @"
echo "===ENFORCE==="
getenforce
echo "===DATA_ADB==="
if [ -d /data/adb ]; then find /data/adb -maxdepth 3 -ls 2>/dev/null | sort; else echo "ABSENT"; fi
echo "===LOOPS==="
for f in /sys/block/loop*/loop/backing_file; do
  [ -r "`$f" ] && echo "`$f=`$(cat "`$f" 2>/dev/null)"
done | sort
echo "===CGROUP_AEGIS==="
if [ -d /sys/fs/cgroup/aegis ]; then find /sys/fs/cgroup/aegis -maxdepth 3 2>/dev/null | sort; else echo "ABSENT"; fi
echo "===PROCS_AEGIS==="
ps -AZ 2>/dev/null | grep -E 'libaegisd|aegis-presenter|libXlorie|aegis-init|aegis-anchor' | grep -v grep || echo "NONE"
echo "===PKG_DATA==="
if [ -d "/data/user/0/$PkgName" ]; then echo "EXISTS"; else echo "ABSENT"; fi
echo "===SDCARD_DL==="
ls -la /sdcard/Download 2>/dev/null || true
echo "===OOM_AEGISD==="
for p in `$(pidof libaegisd.so 2>/dev/null); do
  echo "pid=`$p oom_score_adj=`$(cat /proc/`$p/oom_score_adj 2>/dev/null)"
done
"@ -replace "`r`n", "`n"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($sh))
    return (Invoke-Adb -TargetSerial $TargetSerial -ArgsList @("shell", "echo '$b64' | base64 -d | su 0 sh") -AllowNonZero)
}

function Get-ConversationHeaders {
    if (-not $env:ANTIGRAVITY_LS_ADDRESS -or -not $env:ANTIGRAVITY_CSRF_TOKEN) {
        throw "ANTIGRAVITY_LS_ADDRESS / ANTIGRAVITY_CSRF_TOKEN environment variables are missing."
    }
    return @{
        "Content-Type"             = "application/json"
        "Connect-Protocol-Version" = "1"
        "x-antigravity-csrf-token" = $env:ANTIGRAVITY_CSRF_TOKEN
    }
}

switch ($Phase) {
    "KillEmulators" {
        $lines = & adb devices 2>&1
        foreach ($line in $lines) {
            if ($line -match '^(emulator-\d+)\s+') {
                $emu = $Matches[1]
                if ($emu -eq "emulator-5566") { continue }
                Write-Host "[Referee] Stopping $emu..."
                & adb -s $emu emu kill 2>&1 | Out-Null
            }
        }
        Start-Sleep -Seconds 2
        Write-Host "[Referee] Remaining adb devices:"
        & adb devices
    }

    "SaveSnapshot" {
        Assert-EmulatorSerial -TargetSerial $Serial
        Wait-EmulatorReady -TargetSerial $Serial
        $enforce = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "getenforce")).Trim()
        if ($enforce -ne "Enforcing") {
            throw "SELinux on $Serial is '$enforce', expected 'Enforcing'!"
        }
        Invoke-Adb -TargetSerial $Serial -ArgsList @("logcat", "-c") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 dmesg -c >/dev/null 2>&1 || true") -AllowNonZero | Out-Null
        Write-Host "[Referee] Saving snapshot '$SnapshotName' on $Serial..."
        $snapOut = Invoke-Adb -TargetSerial $Serial -ArgsList @("emu", "avd", "snapshot", "save", $SnapshotName)
        Write-Host $snapOut.Trim()
        Write-Host "[Referee] SaveSnapshot '$SnapshotName' OK on $Serial!"
    }

    "BakeSnapshot" {
        Assert-EmulatorSerial -TargetSerial $Serial
        Wait-EmulatorReady -TargetSerial $Serial
        Ensure-QaFixtures

        Write-Host "[Referee] Enabling adb root & verifying SELinux Enforcing on $Serial..."
        Invoke-Adb -TargetSerial $Serial -ArgsList @("root") -AllowNonZero | Out-Null
        Start-Sleep -Seconds 2
        Wait-EmulatorReady -TargetSerial $Serial

        $enforce = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "getenforce")).Trim()
        if ($enforce -ne "Enforcing") {
            throw "SELinux on $Serial is '$enforce', expected 'Enforcing'!"
        }

        Write-Host "[Referee] Removing any existing AegisBox packages on $Serial..."
        foreach ($p in @(
            "io.github.beingnoability.aegisbox",
            "io.github.beingnoability.aegisbox.debug",
            "io.github.beingnoability.aegisbox.github",
            "io.github.beingnoability.aegisbox.github.debug"
        )) {
            Invoke-Adb -TargetSerial $Serial -ArgsList @("uninstall", $p) -AllowNonZero | Out-Null
        }

        # Clean old temp fixtures and push fresh standardized samples
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "rm -rf /sdcard/Download/qa_samples && mkdir -p /sdcard/Download/qa_samples") | Out-Null
        foreach ($f in @("sample_hello.txt", "sample_photo.png", "sample_compose.yaml", "broken_compose.yaml", "sample_alpine_rootfs.tar.gz")) {
            $localFile = Join-Path $FixtureCacheDir $f
            Invoke-Adb -TargetSerial $Serial -ArgsList @("push", $localFile, "/sdcard/Download/qa_samples/$f") | Out-Null
        }
        # Index new downloads for SAF DocumentsUI picker
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/qa_samples/sample_hello.txt") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/qa_samples/sample_compose.yaml") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/qa_samples/sample_alpine_rootfs.tar.gz") -AllowNonZero | Out-Null

        # Keep screen awake while plugged in, disable animations slightly? No — keep realistic default animations!
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "settings put global stay_on_while_plugged_in 3") | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "input keyevent 82") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "wm dismiss-keyguard") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "input keyevent 3") -AllowNonZero | Out-Null
        Start-Sleep -Seconds 2

        Write-Host "[Referee] Verifying emulator internet reachability..."
        $netCheck = Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "ping -c 1 -W 3 1.1.1.1") -AllowNonZero
        Write-Host $netCheck.Trim()

        Write-Host "[Referee] Saving golden snapshot 'qa_clean_base' on $Serial..."
        $snapOut = Invoke-Adb -TargetSerial $Serial -ArgsList @("emu", "avd", "snapshot", "save", "qa_clean_base")
        Write-Host $snapOut.Trim()
        Write-Host "[Referee] BakeSnapshot OK on $Serial!"
    }

    "Prepare" {
        Assert-EmulatorSerial -TargetSerial $Serial
        if (-not (Test-Path $ApkPath)) {
            throw "APK not found at: $ApkPath"
        }

        New-Item -ItemType Directory -Force -Path $RunAuditDir | Out-Null
        if (Test-Path $TesterWorkDir) {
            Remove-Item -Recurse -Force $TesterWorkDir
        }
        New-Item -ItemType Directory -Force -Path $TesterWorkDir | Out-Null

        if ($UseSnapshot) {
            Write-Host "[Referee] Loading snapshot '$SnapshotName' on $Serial..."
            Invoke-Adb -TargetSerial $Serial -ArgsList @("emu", "avd", "snapshot", "load", $SnapshotName) | Out-Null
            Start-Sleep -Seconds 3
            Wait-EmulatorReady -TargetSerial $Serial
        } else {
            Wait-EmulatorReady -TargetSerial $Serial
            Invoke-Adb -TargetSerial $Serial -ArgsList @("root") -AllowNonZero | Out-Null
            Start-Sleep -Seconds 2
            Wait-EmulatorReady -TargetSerial $Serial
            Ensure-QaFixtures
            Write-Host "[Referee] Performing clean reset & fixture sync on $Serial..."
            foreach ($p in @(
                "io.github.beingnoability.aegisbox",
                "io.github.beingnoability.aegisbox.debug",
                "io.github.beingnoability.aegisbox.github",
                "io.github.beingnoability.aegisbox.github.debug"
            )) {
                Invoke-Adb -TargetSerial $Serial -ArgsList @("uninstall", $p) -AllowNonZero | Out-Null
            }
            Start-Sleep -Seconds 2
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "rm -rf /sdcard/Download/qa_samples && mkdir -p /sdcard/Download/qa_samples") | Out-Null
            foreach ($f in @("sample_hello.txt", "sample_photo.png", "sample_compose.yaml", "broken_compose.yaml", "sample_alpine_rootfs.tar.gz")) {
                $localFile = Join-Path $FixtureCacheDir $f
                Invoke-Adb -TargetSerial $Serial -ArgsList @("push", $localFile, "/sdcard/Download/qa_samples/$f") | Out-Null
            }
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "settings put global stay_on_while_plugged_in 3") | Out-Null
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "wm dismiss-keyguard") -AllowNonZero | Out-Null
        }

        # Verify SELinux Enforcing
        $enforce = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "getenforce")).Trim()
        if ($enforce -ne "Enforcing") {
            throw "VETO: SELinux is '$enforce', expected 'Enforcing' on $Serial"
        }

        # Apply persona device settings before launching app
        if ($NightMode -eq "dark") {
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "cmd uimode night yes") | Out-Null
        } elseif ($NightMode -eq "light") {
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "cmd uimode night no") | Out-Null
        }
        if ($FontScale) {
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "settings put system font_scale $FontScale") | Out-Null
        } else {
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "settings put system font_scale 1.0") | Out-Null
        }

        # Clear logcat & dmesg, capture pre-test baseline
        Invoke-Adb -TargetSerial $Serial -ArgsList @("logcat", "-c") | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 dmesg -c >/dev/null 2>&1 || true") -AllowNonZero | Out-Null
        $baseline = Capture-DeviceState -TargetSerial $Serial -PkgName $Pkg
        $baseline | Set-Content -Path (Join-Path $RunAuditDir "baseline.txt") -Encoding UTF8

        if (-not $SkipInstallApk) {
            Write-Host "[Referee] Installing APK on $Serial..."
            Invoke-Adb -TargetSerial $Serial -ArgsList @("install", "-r", "-g", $ApkPath) | Out-Null
        }

        if ($Locale) {
            Write-Host "[Referee] Setting per-app locale '$Locale' on $Serial..."
            Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "cmd locale set-app-locales $Pkg --locales $Locale") -AllowNonZero | Out-Null
        }

        # Wake screen and launch AegisBox
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "input keyevent 224") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "wm dismiss-keyguard") -AllowNonZero | Out-Null
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "am start -n $Pkg/io.github.beingnoability.aegisbox.MainActivity") | Out-Null
        Start-Sleep -Seconds 3

        if (-not $SkipConnectDaemon) {
            Write-Host "[Referee] Waiting for .avd_session_token and connecting daemon (simulating KernelSU root grant)..."
            $tokReady = $false
            for ($i = 0; $i -lt 15; $i++) {
                $chk = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 test -f /data/user/0/$Pkg/cache/run/.avd_session_token && echo YES || echo NO") -AllowNonZero).Trim()
                if ($chk -eq "YES") {
                    $tokReady = $true
                    break
                }
                Start-Sleep -Seconds 1
            }
            if (-not $tokReady) {
                Write-Host "[Referee] Token not written on auto-launch; trying to start foreground service or waiting..."
            }
            & (Join-Path $WorkspaceRoot "scripts\avd_connect_daemon.ps1") -Serial $Serial -Pkg $Pkg
            Start-Sleep -Seconds 2
            $alive = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 ps -AZ | grep libaegisd | grep -v grep") -AllowNonZero).Trim()
            if (-not $alive) {
                throw "Prepare failed: libaegisd.so is not running after avd_connect_daemon.ps1!"
            }
            Write-Host "[Referee] Daemon connected: $alive"
        }

        Write-Host "[Referee] Prepare COMPLETE. Serial=$Serial WorkDir=$TesterWorkDir AuditDir=$RunAuditDir"
    }

    "UpgradeApk" {
        Assert-EmulatorSerial -TargetSerial $Serial
        if (-not (Test-Path $ApkPath)) {
            throw "APK not found at: $ApkPath"
        }
        $prePid = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 pidof libaegisd.so") -AllowNonZero).Trim()
        Write-Host "[Referee] Pre-upgrade libaegisd.so PID: $prePid"
        Invoke-Adb -TargetSerial $Serial -ArgsList @("install", "-r", $ApkPath) | Out-Null
        Start-Sleep -Seconds 3
        $postPid = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 pidof libaegisd.so") -AllowNonZero).Trim()
        Write-Host "[Referee] Post-upgrade libaegisd.so PID: $postPid"
        if ($prePid -and ($prePid -ne $postPid)) {
            Write-Warning "UPGRADE_PID_CHANGED: pre=$prePid post=$postPid (daemon restarted or died during adb install -r!)"
        }
        Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "am start -n $Pkg/io.github.beingnoability.aegisbox.MainActivity") | Out-Null
        Start-Sleep -Seconds 2
    }

    "Audit" {
        Assert-EmulatorSerial -TargetSerial $Serial
        New-Item -ItemType Directory -Force -Path $RunAuditDir | Out-Null

        $vetoes = New-Object System.Collections.Generic.List[string]

        # 1. Capture post-test state & full logcat
        $postState = Capture-DeviceState -TargetSerial $Serial -PkgName $Pkg
        $postState | Set-Content -Path (Join-Path $RunAuditDir "post_state.txt") -Encoding UTF8

        $logcatPath = Join-Path $RunAuditDir "logcat.txt"
        $logcat = Invoke-Adb -TargetSerial $Serial -ArgsList @("logcat", "-d") -AllowNonZero
        $logcat | Set-Content -Path $logcatPath -Encoding UTF8

        # 2. SELinux Enforcing check
        $enforce = (Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "getenforce") -AllowNonZero).Trim()
        if ($enforce -ne "Enforcing") {
            $vetoes.Add("SELINUX_NOT_ENFORCING: $enforce")
        }

        # 3. Zero AegisBox AVC denials (logcat + dmesg)
        $dmesg = Invoke-Adb -TargetSerial $Serial -ArgsList @("shell", "su 0 dmesg 2>/dev/null || true") -AllowNonZero
        $dmesg | Set-Content -Path (Join-Path $RunAuditDir "dmesg.txt") -Encoding UTF8
        $avcLines = @(($logcat + "`n" + $dmesg) -split "`n" | Where-Object { $_ -match 'avc:\s+denied' -and $_ -match 'aegisbox|libaegisd|aegis-|Xlorie|media_rw_data_file|untrusted_app.*sock|su:fd|usb_device|ttyACM' })
        if ($avcLines.Count -gt 0) {
            $avcLines | Set-Content -Path (Join-Path $RunAuditDir "avc_denials.txt") -Encoding UTF8
            $vetoes.Add("SELINUX_AVC_DENIALS: count=$($avcLines.Count) (see avc_denials.txt)")
        }

        # 4. Zero uncaught crashes / ANRs / native tombstones for AegisBox
        $rawLines = $logcat -split "`n"
        $aegisCrashes = New-Object System.Collections.Generic.List[string]
        for ($i = 0; $i -lt $rawLines.Count; $i++) {
            if ($rawLines[$i] -match 'FATAL EXCEPTION' -or $rawLines[$i] -match 'ANR in io\.github\.beingnoability\.aegisbox' -or ($rawLines[$i] -match 'Fatal signal (11|6|7) \((SIGSEGV|SIGABRT|SIGBUS)\)' -and $rawLines[$i] -match 'aegis|Xlorie')) {
                $endIdx = [Math]::Min($rawLines.Count - 1, $i + 5)
                $snippet = ($rawLines[$i..$endIdx] -join "`n")
                if ($snippet -match 'io\.github\.beingnoability\.aegisbox|libaegisd|aegis-presenter|Xlorie') {
                    $aegisCrashes.Add($snippet)
                }
            }
        }
        if ($aegisCrashes.Count -gt 0) {
            $aegisCrashes | Set-Content -Path (Join-Path $RunAuditDir "crashes.txt") -Encoding UTF8
            $vetoes.Add("UNCAUGHT_CRASH_OR_ANR: count=$($aegisCrashes.Count) (see crashes.txt)")
        }

        # 5. /data/adb immutability check vs baseline
        $baselinePath = Join-Path $RunAuditDir "baseline.txt"
        if (Test-Path $baselinePath) {
            $baseText = Get-Content -Raw $baselinePath
            if ($baseText -match '===DATA_ADB===\r?\n([\s\S]*?)\r?\n===LOOPS===' -and $postState -match '===DATA_ADB===\r?\n([\s\S]*?)\r?\n===LOOPS===') {
                $baseAdb = ($Matches[1]).Trim()
                $null = $baseText -match '===DATA_ADB===\r?\n([\s\S]*?)\r?\n===LOOPS==='
                $bVal = $Matches[1].Trim()
                $null = $postState -match '===DATA_ADB===\r?\n([\s\S]*?)\r?\n===LOOPS==='
                $pVal = $Matches[1].Trim()
                if ($bVal -ne $pVal) {
                    $vetoes.Add("DATA_ADB_MUTATED: baseline differed from post-test!")
                }
            }
        }

        # 6. OOM score or traceless uninstall verification
        if ($ExpectUninstalled) {
            Start-Sleep -Seconds 3
            $postUninst = Capture-DeviceState -TargetSerial $Serial -PkgName $Pkg
            $postUninst | Set-Content -Path (Join-Path $RunAuditDir "post_uninstall_state.txt") -Encoding UTF8
            if ($postUninst -notmatch '===PROCS_AEGIS===\r?\nNONE') {
                $vetoes.Add("UNINSTALL_RESIDUAL_PROCS: AegisBox processes survived >3s after uninstall!")
            }
            if ($postUninst -notmatch '===CGROUP_AEGIS===\r?\nABSENT') {
                $vetoes.Add("UNINSTALL_RESIDUAL_CGROUP: /sys/fs/cgroup/aegis survived uninstall!")
            }
            if ($postUninst -match 'aegisbox') {
                # Check specifically loops section
                if ($postUninst -match '===LOOPS===\r?\n([\s\S]*?)\r?\n===CGROUP_AEGIS===') {
                    if ($Matches[1] -match 'aegisbox') {
                        $vetoes.Add("UNINSTALL_RESIDUAL_LOOP: loop backing_file still references aegisbox!")
                    }
                }
            }
            if ($postUninst -notmatch '===PKG_DATA===\r?\nABSENT') {
                $vetoes.Add("UNINSTALL_RESIDUAL_PKG_DATA: /data/user/0/$Pkg still exists!")
            }
        } else {
            if ($postState -match 'oom_score_adj=(-?\d+)') {
                $oom = $Matches[1]
                if ($oom -ne "-500") {
                    $vetoes.Add("AEGISD_OOM_SCORE_MISMATCH: expected -500, got $oom")
                }
            }
        }

        # 7. Black-box transcript hygiene audit (zero repo reads, zero root/logcat/physical phone)
        $leakFindings = New-Object System.Collections.Generic.List[string]
        if ($ConversationId) {
            $appDataRoot = if ($env:ANTIGRAVITY_APP_DATA_DIR) { $env:ANTIGRAVITY_APP_DATA_DIR } else { Join-Path $env:USERPROFILE ".gemini\antigravity" }
            $transcriptPath = Join-Path $appDataRoot "brain\$ConversationId\.system_generated\logs\transcript.jsonl"
            if (Test-Path $transcriptPath) {
                $tLines = Get-Content $transcriptPath
                foreach ($line in $tLines) {
                    if ($line -match '"tool_calls"') {
                        $forbiddenPatterns = @(
                            'LinuxOnAndroid',
                            'GEMINI\.md',
                            'adb\s+(-s\s+\S+\s+)?root',
                            '\bsu\s+0\b',
                            '\blogcat\b',
                            '192\.168\.',
                            '/sys/fs/cgroup',
                            '/data/user/0/',
                            '/data/adb'
                        )
                        foreach ($pat in $forbiddenPatterns) {
                            if ($line -match $pat) {
                                $leakFindings.Add("TRANSCRIPT_VIOLATION($pat): matched in tool_calls")
                            }
                        }
                    }
                }
            } else {
                $leakFindings.Add("TRANSCRIPT_MISSING: $transcriptPath")
            }
        }
        if ($leakFindings.Count -gt 0) {
            $vetoes.Add("BLACKBOX_INTEGRITY_VIOLATION: $($leakFindings -join '; ')")
        }

        $summary = [PSCustomObject]@{
            runTag          = $RunTag
            serial          = $Serial
            conversationId  = $ConversationId
            timestamp       = (Get-Date -Format "o")
            selinux         = $enforce
            avcCount        = $avcLines.Count
            crashCount      = $aegisCrashes.Count
            expectUninst    = [bool]$ExpectUninstalled
            blackboxLeaks   = @($leakFindings)
            vetoes          = @($vetoes)
            verdict         = $(if ($vetoes.Count -eq 0) { "PASS" } else { "VETO_P0" })
        }
        $summary | ConvertTo-Json -Depth 6 | Set-Content -Path (Join-Path $RunAuditDir "referee_audit.json") -Encoding UTF8
        Write-Host ($summary | ConvertTo-Json -Depth 6)

        if ($vetoes.Count -gt 0) {
            exit 2
        }
    }

    "LaunchTester" {
        if (-not $PromptFile -or -not (Test-Path $PromptFile)) {
            throw "PromptFile is required and must exist: $PromptFile"
        }
        New-Item -ItemType Directory -Force -Path $RunAuditDir | Out-Null
        $promptText = [System.IO.File]::ReadAllText($PromptFile, [System.Text.Encoding]::UTF8)
        $headers = Get-ConversationHeaders
        # Intentionally OMIT projectId so the tester launches as `outside-of-project`
        # with ZERO Active Workspaces, ZERO GEMINI.md, and ZERO project skills!
        $bodyObj = @{
            title  = $Title
            model  = $Model
            tags   = $Tags
            prompt = @(@{ text = $promptText })
        }
        $bodyJson = $bodyObj | ConvertTo-Json -Depth 6
        $bodyBytes = [System.Text.Encoding]::UTF8.GetBytes($bodyJson)
        $res = Invoke-RestMethod -Method Post -Uri "http://$($env:ANTIGRAVITY_LS_ADDRESS)/product.v1.ConversationService/CreateConversation" -Headers $headers -Body $bodyBytes
        $meta = [PSCustomObject]@{
            runTag         = $RunTag
            serial         = $Serial
            conversationId = $res.conversation.id
            projectId      = $res.conversation.metadata.projectId
            title          = $Title
            model          = $Model
            launchedAt     = (Get-Date -Format "o")
        }
        $meta | ConvertTo-Json -Depth 4 | Set-Content -Path (Join-Path $RunAuditDir "tester_meta.json") -Encoding UTF8
        Write-Output "CONVERSATION_ID=$($res.conversation.id) PROJECT_ID=$($res.conversation.metadata.projectId)"
    }

    "CheckTester" {
        if (-not $ConversationId) { throw "ConversationId is required" }
        $headers = Get-ConversationHeaders
        $body = (@{ conversationId = $ConversationId } | ConvertTo-Json)
        $st = Invoke-RestMethod -Method Post -Uri "http://$($env:ANTIGRAVITY_LS_ADDRESS)/product.v1.ConversationService/GetConversation" -Headers $headers -Body $body
        Write-Output "CONVERSATION_ID=$ConversationId RUN_STATE=$($st.state.runState) UPDATED=$($st.state.updateTime)"
    }

    "ArchiveTester" {
        if (-not $ConversationId) { throw "ConversationId is required" }
        $headers = Get-ConversationHeaders
        $body = (@{ conversationId = $ConversationId; annotations = @{ archived = $true } } | ConvertTo-Json -Depth 4)
        Invoke-RestMethod -Method Post -Uri "http://$($env:ANTIGRAVITY_LS_ADDRESS)/product.v1.ConversationService/UpdateConversation" -Headers $headers -Body $body | Out-Null
        Write-Output "ARCHIVED=$ConversationId"
    }
}
