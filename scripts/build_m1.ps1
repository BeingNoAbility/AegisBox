<#
.SYNOPSIS
  One-command reproducible build for AegisBox (Rust 16KB cross-arch runtime + Android flavored APK).
#>
param(
    [ValidateSet('github', 'standard')]
    [string]$Flavor = 'github',
    [ValidateSet('debug', 'release')]
    [string]$BuildType = 'debug',
    [switch]$Verify16KB
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$cargoBin = if ($env:CARGO_HOME) { Join-Path $env:CARGO_HOME 'bin' } else { Join-Path $env:USERPROFILE '.cargo\bin' }
if (Test-Path $cargoBin) {
    $env:Path = "$cargoBin;$env:Path"
}
if (-not $env:ANDROID_NDK_HOME) {
    $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    $ndkParent = Join-Path $sdkRoot 'ndk'
    $latestNdk = if (Test-Path $ndkParent) { Get-ChildItem $ndkParent -Directory | Sort-Object Name -Descending | Select-Object -First 1 } else { $null }
    if (-not $latestNdk) {
        throw "ANDROID_NDK_HOME is not set and no NDK was found under '$ndkParent'. Set ANDROID_NDK_HOME or ANDROID_HOME."
    }
    $env:ANDROID_NDK_HOME = $latestNdk.FullName
}
# Portable NDK CC/AR/Cargo linker overrides across developer workstations
$ndkToolBin = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin"
$env:CC_aarch64_linux_android = "$ndkToolBin\aarch64-linux-android33-clang.cmd"
$env:AR_aarch64_linux_android = "$ndkToolBin\llvm-ar.exe"
$env:CC_x86_64_linux_android  = "$ndkToolBin\x86_64-linux-android33-clang.cmd"
$env:AR_x86_64_linux_android  = "$ndkToolBin\llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$ndkToolBin\aarch64-linux-android33-clang.cmd"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_AR     = "$ndkToolBin\llvm-ar.exe"
$env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER  = "$ndkToolBin\x86_64-linux-android33-clang.cmd"
$env:CARGO_TARGET_X86_64_LINUX_ANDROID_AR      = "$ndkToolBin\llvm-ar.exe"

Write-Host ">>> Building 16KB-aligned Rust binaries (arm64-v8a + x86_64)..." -ForegroundColor Cyan
Set-Location (Join-Path $root 'runtime')

# 1. Host daemon aegisd (dynamically linked to device Bionic libc.so for __system_property_wait)
$env:RUSTFLAGS = ""
cargo build --release -p aegisd --target aarch64-linux-android; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
cargo build --release -p aegisd --target x86_64-linux-android; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2. Container helpers aegis-init & aegis-sudo: 100% static 16KB-aligned Bionic (+crt-static)
#    Zero .so dependencies inside any Linux distro AND immune to x86_64 musl's hardcoded PAGE_SIZE=4096!
$rtArm = (Get-ChildItem "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\lib\clang" -Recurse -Filter "libclang_rt.builtins-aarch64-android.a" | Select-Object -First 1).FullName -replace '\\','/'
$rtX64 = (Get-ChildItem "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\lib\clang" -Recurse -Filter "libclang_rt.builtins-x86_64-android.a" | Select-Object -First 1).FullName -replace '\\','/'

$env:RUSTFLAGS = "-C target-feature=+crt-static -C link-arg=-static -C link-arg=$rtArm -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
cargo build --release -p aegis-init -p aegis-sudo -p aegis-oci --target aarch64-linux-android; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$env:RUSTFLAGS = "-C target-feature=+crt-static -C link-arg=-static -C link-arg=$rtX64 -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
cargo build --release -p aegis-init -p aegis-sudo -p aegis-oci --target x86_64-linux-android; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$env:RUSTFLAGS = ""

$armDir = Join-Path $root 'android\app\src\main\jniLibs\arm64-v8a'
$x64Dir = Join-Path $root 'android\app\src\main\jniLibs\x86_64'
New-Item -ItemType Directory -Force -Path $armDir, $x64Dir | Out-Null

Copy-Item "$root\runtime\target\aarch64-linux-android\release\aegisd" "$armDir\libaegisd.so" -Force
Copy-Item "$root\runtime\target\x86_64-linux-android\release\aegisd" "$x64Dir\libaegisd.so" -Force
Copy-Item "$root\runtime\target\aarch64-linux-android\release\aegis-init" "$armDir\libaegis_init.so" -Force
Copy-Item "$root\runtime\target\x86_64-linux-android\release\aegis-init" "$x64Dir\libaegis_init.so" -Force
Copy-Item "$root\runtime\target\aarch64-linux-android\release\aegis-sudo" "$armDir\libaegis_sudo.so" -Force
Copy-Item "$root\runtime\target\x86_64-linux-android\release\aegis-sudo" "$x64Dir\libaegis_sudo.so" -Force
Copy-Item "$root\runtime\target\aarch64-linux-android\release\aegis-oci" "$armDir\libaegis_oci.so" -Force
Copy-Item "$root\runtime\target\x86_64-linux-android\release\aegis-oci" "$x64Dir\libaegis_oci.so" -Force

# 3. Compile 16KB-aligned C/C++20 native components (aegis-presenter + zero-libc libaegis-sysvshm.so)
Write-Host ">>> Building 16KB-aligned aegis-presenter (Vulkan AHB + X11) and zero-libc libaegis_sysvshm.so..." -ForegroundColor Cyan
$ndkBin = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin"
$cppDir = Join-Path $root 'android\app\src\main\cpp'

# Zero-libc DT_NEEDED-free SysV SHM shim (runs inside musl/glibc Linux containers on CONFIG_SYSVIPC=n GKI!)
# -mno-outline-atomics prevents libgcc/compiler-rt __aarch64_ldadd4/swp4 UND references on ARM64!
# -fno-builtin prevents -O2 loop idiom recognizer from emitting memset/memcpy calls.
# -Wl,--no-undefined fails the build immediately if ANY non-weak symbol is left unresolved!
& "$ndkBin\aarch64-linux-android33-clang.cmd" -O2 -shared -fPIC -nostdlib -fno-stack-protector -fno-builtin -mno-outline-atomics `
    "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" "-Wl,--soname,libaegis-sysvshm.so" "-Wl,--no-undefined" `
    "$cppDir\aegis_sysvshm.c" -o "$armDir\libaegis_sysvshm.so"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& "$ndkBin\x86_64-linux-android33-clang.cmd" -O2 -shared -fPIC -nostdlib -fno-stack-protector -fno-builtin `
    "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" "-Wl,--soname,libaegis-sysvshm.so" "-Wl,--no-undefined" `
    "$cppDir\aegis_sysvshm.c" -o "$x64Dir\libaegis_sysvshm.so"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Independent privileged Vulkan AHB + X11 XTEST/Clipboard/XI2 presenter executable (packaged as jniLibs/<abi>/libaegis_presenter.so)
& "$ndkBin\aarch64-linux-android33-clang++.cmd" -O2 -std=c++20 -fPIE -pie `
    "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" -static-libstdc++ `
    "-I$cppDir" "$cppDir\aegis_presenter_main.cpp" "$cppDir\presenter_x11.cpp" "$cppDir\presenter_xlorie_input.cpp" "$cppDir\presenter_clipboard.cpp" "$cppDir\presenter_clipboard_recv.cpp" "$cppDir\presenter_vulkan.cpp" `
    -landroid -lvulkan -llog -o "$armDir\libaegis_presenter.so"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& "$ndkBin\x86_64-linux-android33-clang++.cmd" -O2 -std=c++20 -fPIE -pie `
    "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" -static-libstdc++ `
    "-I$cppDir" "$cppDir\aegis_presenter_main.cpp" "$cppDir\presenter_x11.cpp" "$cppDir\presenter_xlorie_input.cpp" "$cppDir\presenter_clipboard.cpp" "$cppDir\presenter_clipboard_recv.cpp" "$cppDir\presenter_vulkan.cpp" `
    -landroid -lvulkan -llog -o "$x64Dir\libaegis_presenter.so"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 4. Ensure upstream virglrenderer (VirGL + Venus) 16KB binaries exist in jniLibs/<abi>/libaegis_virgl.so
if (-not (Test-Path "$armDir\libaegis_virgl.so") -or -not (Test-Path "$x64Dir\libaegis_virgl.so")) {
    Write-Host ">>> Building upstream virglrenderer (libaegis_virgl.so) for arm64-v8a & x86_64..." -ForegroundColor Cyan
    & (Join-Path $PSScriptRoot 'build_virgl.ps1')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

# 5. Ensure standalone headless GPLv3 Xlorie (libaegis_xlorie.so) 16KB binaries exist and are up to date
$xlorieInputs = @(
    (Join-Path $cppDir 'aegis_xlorie_main.c'),
    (Join-Path $cppDir 'aegis_xlorie_ctrl.h'),
    (Join-Path $cppDir 'aegis_xlorie_input.c'),
    (Join-Path $cppDir 'aegis_display_proto.h'),
    (Join-Path $PSScriptRoot 'build_xlorie.ps1')
)
$needXlorie = (-not (Test-Path "$armDir\libaegis_xlorie.so")) -or (-not (Test-Path "$x64Dir\libaegis_xlorie.so"))
if (-not $needXlorie) {
    $srcTime = [DateTime]::MinValue
    foreach ($inp in $xlorieInputs) {
        if ((Test-Path $inp) -and (Get-Item $inp).LastWriteTimeUtc -gt $srcTime) {
            $srcTime = (Get-Item $inp).LastWriteTimeUtc
        }
    }
    if ((Get-Item "$armDir\libaegis_xlorie.so").LastWriteTimeUtc -lt $srcTime -or
        (Get-Item "$x64Dir\libaegis_xlorie.so").LastWriteTimeUtc -lt $srcTime) {
        $needXlorie = $true
    }
}
if ($needXlorie) {
    Write-Host ">>> Building standalone headless Xlorie (libaegis_xlorie.so) for arm64-v8a & x86_64..." -ForegroundColor Cyan
    & (Join-Path $PSScriptRoot 'build_xlorie.ps1')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$flavorCap = $Flavor.Substring(0, 1).ToUpper() + $Flavor.Substring(1)
$typeCap = $BuildType.Substring(0, 1).ToUpper() + $BuildType.Substring(1)
$assembleTask = "assemble${flavorCap}${typeCap}"

Write-Host ">>> Building Android APK ($assembleTask)..." -ForegroundColor Cyan
if (-not $env:JAVA_HOME) {
    $adoptiumRoot = Join-Path $env:ProgramFiles 'Eclipse Adoptium'
    $jdk = if (Test-Path $adoptiumRoot) { Get-ChildItem $adoptiumRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1 } else { $null }
    if ($jdk) {
        $env:JAVA_HOME = $jdk.FullName
        $env:Path = "$($jdk.FullName)\bin;$env:Path"
    }
}
Set-Location (Join-Path $root 'android')
.\gradlew.bat $assembleTask
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$apkName = if ($BuildType -eq 'release') { "app-$Flavor-release-unsigned.apk" } else { "app-$Flavor-debug.apk" }
$apk = Join-Path $root "android\app\build\outputs\apk\$Flavor\$BuildType\$apkName"
if (-not (Test-Path $apk) -and $BuildType -eq 'release') {
    $apk = Join-Path $root "android\app\build\outputs\apk\$Flavor\$BuildType\app-$Flavor-release.apk"
}
Write-Host ">>> APK ready: $apk" -ForegroundColor Green

if ($Verify16KB) {
    $readelf = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
    $tmpUnzip = "$env:TEMP\aegis_apk_16k_check"
    if (Test-Path $tmpUnzip) { Remove-Item -Recurse -Force $tmpUnzip }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::ExtractToDirectory($apk, $tmpUnzip)
    Get-ChildItem "$tmpUnzip\lib" -Recurse -Filter "*.so" | ForEach-Object {
        $phdrs = & $readelf -l $_.FullName
        $loads = $phdrs | Select-String '^\s*LOAD\s'
        $badAlign = 0
        $badCongruence = 0
        foreach ($l in $loads) {
            $cols = ($l.Line.Trim() -split '\s+')
            $pOffset = [Convert]::ToUInt64($cols[1], 16)
            $pVaddr = [Convert]::ToUInt64($cols[2], 16)
            $pAlign = [Convert]::ToUInt64($cols[-1], 16)
            if ($pAlign -lt 16384 -or ($pAlign % 16384) -ne 0) { $badAlign++ }
            if (($pOffset % 16384) -ne ($pVaddr % 16384)) { $badCongruence++ }
        }
        Write-Host ("  ELF 16KB: {0}/{1} -> LOADs={2}, badAlign={3}, badMod16K={4}" -f $_.Directory.Name, $_.Name, $loads.Count, $badAlign, $badCongruence)
        if ($badAlign -gt 0 -or $badCongruence -gt 0) {
            throw "16KB alignment/congruence check failed on $($_.FullName) (badAlign=$badAlign, badMod16K=$badCongruence)"
        }
        if ($_.Name -eq 'libaegis_sysvshm.so') {
            $needed = & $readelf -d $_.FullName | Select-String 'NEEDED'
            $dynSyms = & $readelf --dyn-syms $_.FullName
            $globalUnd = $dynSyms | Select-String '\bUND\b' | Where-Object { $_ -notmatch '\bWEAK\b' -and $_ -notmatch '^\s*0:' }
            $badWeakUnd = $dynSyms | Select-String '\bWEAK\b.*\bUND\b' | Where-Object { $_ -notmatch '(__errno_location|__errno)\s*$' }
            Write-Host ("    Zero-libc check: {0}/{1} -> DT_NEEDED={2}, GLOBAL_UND={3}, UNEXPECTED_WEAK_UND={4}" -f $_.Directory.Name, $_.Name, $needed.Count, $globalUnd.Count, $badWeakUnd.Count)
            if ($needed.Count -gt 0) { throw "libaegis_sysvshm.so MUST have zero DT_NEEDED entries!" }
            if ($globalUnd.Count -gt 0) { throw "libaegis_sysvshm.so has unresolved GLOBAL UND symbols: $($globalUnd -join '; ')" }
            if ($badWeakUnd.Count -gt 0) { throw "libaegis_sysvshm.so has unexpected WEAK UND symbols: $($badWeakUnd -join '; ')" }
        }
        if ($_.Name -in @('libaegisd.so', 'libaegis_presenter.so', 'libaegis_virgl.so', 'libaegis_xlorie.so')) {
            $interp = $phdrs | Select-String 'INTERP'
            Write-Host ("    PIE executable check: {0}/{1} -> INTERP={2}" -f $_.Directory.Name, $_.Name, $interp.Count)
            if ($interp.Count -eq 0) { throw "$($_.Name) MUST be an executable PIE with PT_INTERP!" }
        }
        if ($_.Name -in @('libaegis_init.so', 'libaegis_sudo.so', 'libaegis_oci.so')) {
            $interp = $phdrs | Select-String 'INTERP'
            $needed = & $readelf -d $_.FullName | Select-String 'NEEDED'
            Write-Host ("    Static 16KB Bionic check: {0}/{1} -> INTERP={2}, DT_NEEDED={3}" -f $_.Directory.Name, $_.Name, $interp.Count, $needed.Count)
            if ($interp.Count -gt 0 -or $needed.Count -gt 0) {
                throw "$($_.Name) MUST be 100% static (INTERP=0, DT_NEEDED=0)!"
            }
        }
    }
    Remove-Item -Recurse -Force $tmpUnzip
}
