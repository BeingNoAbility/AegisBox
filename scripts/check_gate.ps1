<#
.SYNOPSIS
    AegisBox Unified Quality, Security Red-Line, 16KB ELF, Test, and Per-File LOC Gate.
.PARAMETER SkipBuild
    Skip slow native/APK build (`build_m1.ps1 -Verify16KB`) and Gradle lint for rapid static + unit iteration.
#>
param(
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$cargoBin = if ($env:CARGO_HOME) { Join-Path $env:CARGO_HOME 'bin' } else { Join-Path $env:USERPROFILE '.cargo\bin' }
if (Test-Path $cargoBin) {
    $env:PATH = "$cargoBin;$env:PATH"
}
$failures = New-Object System.Collections.Generic.List[string]

function Step-Header($title) {
    Write-Host ""
    Write-Host "==================================================================" -ForegroundColor Cyan
    Write-Host ">>> $title" -ForegroundColor Cyan
    Write-Host "==================================================================" -ForegroundColor Cyan
}

function Get-RepoRelPath {
    param([string]$FullPath)
    $prefix = $RepoRoot.TrimEnd('\') + '\'
    if ($FullPath.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $FullPath.Substring($prefix.Length).Replace('\', '/')
    }
    return $FullPath.Replace('\', '/')
}

try {
    # 1. Rust Host Unit Tests + Cross-Target Production Clippy Gate
    Step-Header "1/5 Rust Host Unit Tests & Production Clippy Gate"
    Push-Location (Join-Path $RepoRoot "runtime")
    try {
        cargo test -p aegis-proto -p aegis-init -p aegis-sudo
        if ($LASTEXITCODE -ne 0) { $failures.Add("cargo test -p aegis-proto -p aegis-init -p aegis-sudo failed ($LASTEXITCODE)") }
        if (-not $env:ANDROID_NDK_HOME) {
            $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
            $ndkParent = Join-Path $sdkRoot 'ndk'
            $latestNdk = if (Test-Path $ndkParent) { Get-ChildItem $ndkParent -Directory | Sort-Object Name -Descending | Select-Object -First 1 } else { $null }
            if (-not $latestNdk) {
                throw "ANDROID_NDK_HOME is not set and no NDK was found under '$ndkParent'. Set ANDROID_NDK_HOME or ANDROID_HOME."
            }
            $env:ANDROID_NDK_HOME = $latestNdk.FullName
        }
        $ndkToolBin = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin"
        $env:CC_x86_64_linux_android = "$ndkToolBin\x86_64-linux-android33-clang.cmd"
        $env:AR_x86_64_linux_android = "$ndkToolBin\llvm-ar.exe"
        cargo clippy --target x86_64-linux-android -p aegis-proto -p aegis-init -p aegis-sudo -p aegis-oci -p aegisd --lib --bins -- -D clippy::unwrap_used -D clippy::expect_used -D clippy::undocumented_unsafe_blocks
        if ($LASTEXITCODE -ne 0) { $failures.Add("cargo clippy production unwrap_used/expect_used/undocumented_unsafe_blocks gate failed ($LASTEXITCODE)") }
    } finally {
        Pop-Location
    }

    # 2. Native 16KB Build + APK + ELF Verification
    if (-not $SkipBuild) {
        Step-Header "2/5 Native ARM64+x86_64 Build, APK & 16KB ELF Verification"
        Push-Location $RepoRoot
        try {
            & (Join-Path $RepoRoot "scripts\build_m1.ps1") -Verify16KB
            if ($LASTEXITCODE -ne 0) { $failures.Add("build_m1.ps1 -Verify16KB failed ($LASTEXITCODE)") }
        } finally {
            Set-Location $RepoRoot
            Pop-Location
        }
    } else {
        Write-Host ">>> [SKIP] 2/5 build_m1.ps1 -Verify16KB (-SkipBuild)" -ForegroundColor Yellow
    }

    # 3. Android JVM Unit Tests (+ Lint when full build enabled)
    Step-Header "3/5 Android JVM Unit Tests & Lint"
    Push-Location (Join-Path $RepoRoot "android")
    try {
        if ($SkipBuild) {
            .\gradlew.bat :app:testGithubDebugUnitTest
        } else {
            .\gradlew.bat :app:testGithubDebugUnitTest :app:lintGithubDebug :app:assembleStandardDebug
        }
        if ($LASTEXITCODE -ne 0) { $failures.Add("Gradle test/lint failed ($LASTEXITCODE)") }
    } finally {
        Pop-Location
    }

    # 4. Three Non-Negotiable Red Lines & Dead-Compat Static Security Gate
    Step-Header "4/5 Three Red Lines & Pre-Release Self-Compat Regression Gate"
    $manifestPaths = @((Join-Path $RepoRoot "android\app\src\main\AndroidManifest.xml"))
    foreach ($variant in @("githubDebug", "standardDebug")) {
        $vCap = $variant.Substring(0, 1).ToUpper() + $variant.Substring(1)
        $mergedManifest = Join-Path $RepoRoot "android\app\build\intermediates\merged_manifests\$variant\process${vCap}Manifest\AndroidManifest.xml"
        if (-not $SkipBuild -and (Test-Path $mergedManifest)) {
            $manifestPaths += $mergedManifest
        }
    }
    foreach ($manifestPath in $manifestPaths) {
        [xml]$manifestXml = Get-Content $manifestPath -Raw
        $nsMgr = New-Object System.Xml.XmlNamespaceManager($manifestXml.NameTable)
        $nsMgr.AddNamespace("android", "http://schemas.android.com/apk/res/android")
        $declaredPerms = $manifestXml.SelectNodes("//uses-permission/@android:name", $nsMgr) | ForEach-Object { $_.Value }
        foreach ($perm in $declaredPerms) {
            if ($perm -match 'MANAGE_EXTERNAL_STORAGE|READ_MEDIA_|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE') {
                $failures.Add("Red Line #2 violation: $manifestPath declares forbidden permission $perm")
            }
        }
        $allowBackup = $manifestXml.SelectSingleNode("/manifest/application/@android:allowBackup", $nsMgr)
        if (-not $allowBackup -or $allowBackup.Value -ne "false") {
            $failures.Add("Red Line #3 violation: $manifestPath missing android:allowBackup=`"false`"")
        }
        if ($declaredPerms -notcontains "android.permission.REQUEST_DELETE_PACKAGES") {
            $failures.Add("Red Line #3 violation: $manifestPath missing android.permission.REQUEST_DELETE_PACKAGES (required for ACTION_DELETE uninstall prompt on API 28+)")
        }
    }

    $prodFiles = Get-ChildItem -Recurse -File (Join-Path $RepoRoot "runtime"), (Join-Path $RepoRoot "android\app\src\main") `
        -Include *.rs,*.kt,*.c,*.cpp,*.h | Where-Object {
            $_.FullName -notmatch '\\(target|build|\.gradle|\.cxx|aegis-redteam)\\'
        }
    foreach ($pattern in @(
        @{ Regex = '/data/adb/modules'; Label = 'Red Line #1 (/data/adb/modules)' },
        @{ Regex = 'sepolicy\.rule'; Label = 'Red Line #1 (sepolicy.rule)' },
        @{ Regex = 'post-fs-data\.sh|boot-completed\.d'; Label = 'Red Line #1 (KernelSU boot script)' },
        @{ Regex = '\b(is_oci_uid_block_tun_safe|enable_gpu_passthrough|enable_systemd|updateInstanceSystemd|XvfbMmapSource|ensureAlpineMiniRootfs|socks5ProxyUrl)\b'; Label = 'Removed pre-release self-compat symbol' }
    )) {
        $hits = Select-String -Path $prodFiles -Pattern $pattern.Regex | Where-Object {
            # Ignore pure documentation/comment lines (//, /*, *, ///)
            $_.Line.Trim() -notmatch '^(//|/\*|\*)'
        }
        if ($hits) {
            foreach ($h in $hits) {
                $rel = Get-RepoRelPath $h.Path
                $failures.Add("$($pattern.Label) hit in ${rel}:$($h.LineNumber): $($h.Line.Trim())")
            }
        }
    }

    # Design-system static gate: zero legacy AegisColors.* and zero raw Color(0x...) outside ui/theme/ & ANSI-16
    $kotlinMainFiles = Get-ChildItem -Recurse -File (Join-Path $RepoRoot "android\app\src\main\kotlin") -Include *.kt
    $legacyColorHits = Select-String -Path $kotlinMainFiles -Pattern '\bAegisColors\.' | Where-Object {
        $_.Line.Trim() -notmatch '^(//|/\*|\*)'
    }
    foreach ($h in $legacyColorHits) {
        $rel = Get-RepoRelPath $h.Path
        $failures.Add("Design-system violation (legacy AegisColors.) in ${rel}:$($h.LineNumber): $($h.Line.Trim())")
    }
    $nonThemeKotlinFiles = $kotlinMainFiles | Where-Object {
        $_.FullName -notmatch '\\ui\\theme\\' -and $_.Name -ne 'TermlibTerminalPane.kt'
    }
    $rawColorHits = Select-String -Path $nonThemeKotlinFiles -Pattern '\bColor\(0x' | Where-Object {
        $_.Line.Trim() -notmatch '^(//|/\*|\*)'
    }
    foreach ($h in $rawColorHits) {
        $rel = Get-RepoRelPath $h.Path
        $failures.Add("Design-system violation (raw Color(0x...) outside ui/theme) in ${rel}:$($h.LineNumber): $($h.Line.Trim())")
    }

    # R8 / ProGuard JNI callback preservation gate
    $pgPath = Join-Path $RepoRoot "android\app\proguard-rules.pro"
    if (-not (Test-Path $pgPath)) {
        $failures.Add("R8 gate: missing android\app\proguard-rules.pro")
    } else {
        $pgTxt = Get-Content $pgPath -Raw
        foreach ($rule in @(
            '-keep interface io.github.beingnoability.aegisbox.core.DisplaySessionCallback',
            '-keep class * implements io.github.beingnoability.aegisbox.core.DisplaySessionCallback'
        )) {
            if ($pgTxt -notmatch [regex]::Escape($rule)) {
                $failures.Add("R8 gate: proguard-rules.pro missing required rule: $rule")
            }
        }
    }
    $mapRoot = Join-Path $RepoRoot "android\app\build\outputs\mapping"
    if (-not $SkipBuild -and (Test-Path $mapRoot)) {
        Get-ChildItem $mapRoot -Directory | ForEach-Object {
            $uFile = Join-Path $_.FullName "usage.txt"
            if (Test-Path $uFile) {
                $inCb = $false
                foreach ($line in Get-Content $uFile) {
                    if ($line -notmatch '^\s') {
                        $inCb = ($line -match 'DisplaySessionCallback|DesktopSessionController\$attachDesktopSurfaceLocked\$cb')
                    } elseif ($inCb -and $line -match '\b(onGpuStatus|onFrameStats|onError|onRemoteClipboardChanged|onRemoteCursorPos|onExternalInputReleased)\(') {
                        $failures.Add("R8 gate ($($_.Name)): JNI callback stripped in usage.txt: $($line.Trim())")
                    }
                }
            }
        }
    }
    # Clippy too_many_arguments ratchet across runtime/**/*.rs (ceiling: 12)
    $tooManyArgsMax = 12
    $runtimeRsFiles = Get-ChildItem -Recurse -File (Join-Path $RepoRoot "runtime") -Include *.rs | Where-Object {
        $_.FullName -notmatch '\\(target|build|\.gradle|\.cxx)\\'
    } | Sort-Object { Get-RepoRelPath $_.FullName }
    $tooManyArgsHits = New-Object System.Collections.Generic.List[string]
    foreach ($rf in $runtimeRsFiles) {
        $rel = Get-RepoRelPath $rf.FullName
        $rawLines = [System.IO.File]::ReadAllLines($rf.FullName)
        for ($li = 0; $li -lt $rawLines.Length; $li++) {
            $line = $rawLines[$li]
            $trimmed = $line.Trim()
            if ($trimmed -match '^(//|/\*|\*)') { continue }
            $matchCount = [regex]::Matches($line, 'clippy::too_many_arguments').Count
            for ($mi = 0; $mi -lt $matchCount; $mi++) {
                $tooManyArgsHits.Add("${rel}:$($li + 1): $trimmed")
            }
        }
    }
    $tooManyArgsCount = $tooManyArgsHits.Count
    if ($tooManyArgsCount -gt $tooManyArgsMax) {
        $details = ($tooManyArgsHits | ForEach-Object { "      $_" }) -join "`n"
        $failures.Add("Clippy ratchet fail: clippy::too_many_arguments count $tooManyArgsCount > ceiling $tooManyArgsMax in runtime/:`n$details")
        Write-Host "  [FAIL] Clippy too_many_arguments ratchet: $tooManyArgsCount / $tooManyArgsMax (runtime/**/*.rs)" -ForegroundColor Red
    } else {
        Write-Host "  Clippy too_many_arguments ratchet: $tooManyArgsCount / $tooManyArgsMax (runtime/**/*.rs)" -ForegroundColor Green
    }
    Write-Host "  Manifest, design-system, R8 JNI, ratchet & static red-line checks completed (failures so far: $($failures.Count))."

    # 5. Per-File LOC Soft & Hard Limits (matching scripts/ci/check_gate.sh)
    Step-Header "5/5 Per-File LOC Gate (ALL categories ALWAYS ENFORCED repo-wide)"
    $cfgTestRegex = [regex]'^(\s*)#\[cfg\(test\)\]\s*$'
    $modBlockRegex = [regex]'^(\s*)(?:pub(?:\([^)]*\))?\s+)?mod\s+[A-Za-z_][A-Za-z0-9_]*\s*\{'

    function Get-RustProdLineCount {
        param([string[]]$Lines)
        $total = $Lines.Length
        $prod = 0
        $i = 0
        while ($i -lt $total) {
            $m = $cfgTestRegex.Match($Lines[$i])
            if ($m.Success) {
                $indent = $m.Groups[1].Value
                $modLine = -1
                $lookaheadEnd = [Math]::Min($i + 4, $total)
                for ($j = $i + 1; $j -lt $lookaheadEnd; $j++) {
                    $mm = $modBlockRegex.Match($Lines[$j])
                    if ($mm.Success -and $mm.Groups[1].Value -eq $indent) {
                        $modLine = $j
                        break
                    }
                    $trimmed = $Lines[$j].Trim()
                    if ($trimmed.Length -gt 0 -and -not $trimmed.StartsWith('#[') -and -not $trimmed.StartsWith('//')) {
                        break
                    }
                }
                if ($modLine -ge 0) {
                    if ($Lines[$modLine].TrimEnd().EndsWith('}')) {
                        $i = $modLine + 1
                        continue
                    }
                    $closePattern = '^' + [regex]::Escape($indent) + '\}\s*$'
                    $k = $modLine + 1
                    while ($k -lt $total -and $Lines[$k] -notmatch $closePattern) {
                        $k++
                    }
                    if ($k -lt $total) {
                        $i = $k + 1
                    } else {
                        $i = $total
                    }
                    continue
                }
            }
            $prod++
            $i++
        }
        return $prod
    }

    $allSrc = Get-ChildItem -Recurse -File (Join-Path $RepoRoot "runtime"), (Join-Path $RepoRoot "android\app\src") `
        -Include *.rs,*.kt,*.c,*.cpp,*.h | Where-Object {
            $_.FullName -notmatch '\\(target|build|\.gradle|\.cxx)\\'
        } | Sort-Object { Get-RepoRelPath $_.FullName }

    $softWarnings = 0
    $hardViolations = 0

    foreach ($f in $allSrc) {
        $rel = Get-RepoRelPath $f.FullName
        $rawLines = [System.IO.File]::ReadAllLines($f.FullName)
        $totalLines = $rawLines.Length
        $cat = ""
        $soft = 0
        $hard = 0
        $lines = $totalLines

        $isRustTest = $rel.StartsWith('runtime/aegis-redteam/') -or (
            $rel.StartsWith('runtime/') -and $f.Extension -ceq '.rs' -and (
                $f.Name -ceq 'tests.rs' -or
                $f.Name.EndsWith('_tests.rs') -or
                $f.Name.EndsWith('_test.rs') -or
                $rel.Contains('/tests/')
            )
        )

        if ($isRustTest -or $rel.StartsWith('android/app/src/test/') -or $rel.StartsWith('android/app/src/androidTest/')) {
            $cat = "Test"; $soft = 600; $hard = 950
        } elseif ($f.Extension -ceq '.rs') {
            $cat = "Rust"; $soft = 600; $hard = 900
            $lines = Get-RustProdLineCount -Lines $rawLines
        } elseif ($f.Extension -cin @('.c', '.cpp', '.h')) {
            $cat = "C/C++"; $soft = 600; $hard = 1000
        } elseif ($rel.Contains('/ui/') -and $f.Name -cnotmatch 'ViewModel|Controller|State|Coordinator') {
            $cat = "ComposeUI"; $soft = 400; $hard = 600
        } else {
            $cat = "KotlinCore"; $soft = 500; $hard = 800
        }

        if ($lines -gt $hard) {
            $hardViolations++
            $failures.Add("LOC HARD FAIL [$cat $lines > $hard]: $rel")
            Write-Host ("  [HARD] {0,-10} {1,5}L (limit {2})  {3}" -f $cat, $lines, $hard, $rel) -ForegroundColor Red
        } elseif ($lines -gt $soft) {
            $softWarnings++
            $note = if ($lines -ne $totalLines) { " (prod; ${totalLines}L total)" } else { "" }
            Write-Host ("  [SOFT] {0,-10} {1,5}L (soft  {2})  {3}{4}" -f $cat, $lines, $soft, $rel, $note) -ForegroundColor Yellow
        }
    }
    Write-Host "  LOC Summary: $hardViolations hard-limit failure(s), $softWarnings soft-limit warning(s) across $($allSrc.Count) source file(s)."

    if ($failures.Count -gt 0) {
        Write-Host ""
        Write-Host "=== GATE FAILED ($($failures.Count) issue(s)) ===" -ForegroundColor Red
        foreach ($msg in $failures) {
            Write-Host "  - $msg" -ForegroundColor Red
        }
        exit 1
    }

    Write-Host ""
    Write-Host "=== AEGISBOX CHECK GATE PASSED (0 failures) ===" -ForegroundColor Green
    exit 0
} finally {
    Set-Location $RepoRoot
}
