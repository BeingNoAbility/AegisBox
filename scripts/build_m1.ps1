<#
.SYNOPSIS
  One-command reproducible build for AegisBox M1 (Rust 16KB cross-arch runtime + Android Debug APK).
#>
param(
    [switch]$Verify16KB
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$env:Path = "C:\Users\Agent\.cargo\bin;$env:Path"
if (-not $env:ANDROID_NDK_HOME) {
    $env:ANDROID_NDK_HOME = "C:\Workspace\android-sdk\ndk\28.2.13676358"
}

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
cargo build --release -p aegis-init -p aegis-sudo --target aarch64-linux-android; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$env:RUSTFLAGS = "-C target-feature=+crt-static -C link-arg=-static -C link-arg=$rtX64 -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"
cargo build --release -p aegis-init -p aegis-sudo --target x86_64-linux-android; if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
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

Write-Host ">>> Building Android Debug APK..." -ForegroundColor Cyan
if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory | Sort-Object Name -Descending | Select-Object -First 1
    $env:JAVA_HOME = $jdk.FullName
    $env:Path = "$($jdk.FullName)\bin;$env:Path"
}
Set-Location (Join-Path $root 'android')
.\gradlew.bat assembleDebug
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$apk = Join-Path $root 'android\app\build\outputs\apk\debug\app-debug.apk'
Write-Host ">>> APK ready: $apk" -ForegroundColor Green

if ($Verify16KB) {
    $readelf = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
    $tmpUnzip = "$env:TEMP\aegis_apk_16k_check"
    if (Test-Path $tmpUnzip) { Remove-Item -Recurse -Force $tmpUnzip }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::ExtractToDirectory($apk, $tmpUnzip)
    Get-ChildItem "$tmpUnzip\lib" -Recurse -Filter "*.so" | ForEach-Object {
        $loads = & $readelf -l $_.FullName | Select-String '^\s*LOAD\s'
        $bad = $loads | Where-Object { $_ -notmatch '0x4000\s*$' }
        Write-Host ("  ELF 16KB: {0}/{1} -> LOADs={2}, non-16KB={3}" -f $_.Directory.Name, $_.Name, $loads.Count, $bad.Count)
        if ($bad.Count -gt 0) { throw "16KB alignment check failed on $($_.FullName)" }
    }
    Remove-Item -Recurse -Force $tmpUnzip
}
