<#
.SYNOPSIS
  Cross-compile standalone headless GPLv3 Xlorie (Xorg DDX: DRI3 + Present + MIT-SHM + XTEST + RandR + GLX)
  for Android NDK r28c as 16KB-aligned PIE executables (`jniLibs/<abi>/libaegis_xlorie.so`) for arm64-v8a & x86_64.
#>
param(
    [string]$ThirdPartyDir = $(if ($env:AEGIS_THIRDPARTY_DIR) { $env:AEGIS_THIRDPARTY_DIR } else { Join-Path $env:TEMP 'aegis-thirdparty' }),
    [switch]$Clean
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }

if (-not $env:ANDROID_NDK_HOME) {
    $ndkParent = Join-Path $sdkRoot 'ndk'
    $latestNdk = if (Test-Path $ndkParent) { Get-ChildItem $ndkParent -Directory | Sort-Object Name -Descending | Select-Object -First 1 } else { $null }
    if (-not $latestNdk) {
        throw "ANDROID_NDK_HOME is not set and no NDK was found under '$ndkParent'. Set ANDROID_NDK_HOME or ANDROID_HOME."
    }
    $env:ANDROID_NDK_HOME = $latestNdk.FullName
}
$ndkBin = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin"
$sdkCmakeDir = Join-Path $sdkRoot 'cmake'
$cmakeExe = if (Test-Path $sdkCmakeDir) {
    (Get-ChildItem $sdkCmakeDir -Recurse -Filter 'cmake.exe' -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
} else { $null }
if (-not $cmakeExe) {
    $cmakeCmd = Get-Command cmake -ErrorAction SilentlyContinue
    if ($cmakeCmd) { $cmakeExe = $cmakeCmd.Source }
}
$ninjaExe = if (Test-Path $sdkCmakeDir) {
    (Get-ChildItem $sdkCmakeDir -Recurse -Filter 'ninja.exe' -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
} else { $null }
if (-not $ninjaExe) {
    $ninjaCmd = Get-Command ninja -ErrorAction SilentlyContinue
    if ($ninjaCmd) { $ninjaExe = $ninjaCmd.Source }
}
if (-not $cmakeExe -or -not $ninjaExe) { throw "Android SDK cmake/ninja not found under '$sdkCmakeDir' or PATH" }

# Ensure Git's patch.exe is in PATH so termux-x11's find_package(Patch) succeeds on Windows
$gitCmd = Get-Command git -ErrorAction SilentlyContinue
$gitUsrBin = if ($gitCmd) { Join-Path (Split-Path -Parent (Split-Path -Parent $gitCmd.Source)) 'usr\bin' } else { Join-Path $env:ProgramFiles 'Git\usr\bin' }
if (Test-Path $gitUsrBin) {
    $env:PATH = "$gitUsrBin;$(Split-Path -Parent $ninjaExe);$env:PATH"
} else {
    $env:PATH = "$(Split-Path -Parent $ninjaExe);$env:PATH"
}

$PinnedCommit = 'f380e280fd6c659005d3116f0cce7ead05751f63'
$x11Src = Join-Path $ThirdPartyDir 'termux-x11'
if (-not (Test-Path $x11Src)) {
    git clone --depth 1 https://github.com/termux/termux-x11.git $x11Src
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
# Ensure pinned commit is present even when upstream has moved past shallow --depth 1 HEAD!
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
git -C $x11Src cat-file -e "$PinnedCommit^{commit}" 2>$null
$hasCommit = ($LASTEXITCODE -eq 0)
$ErrorActionPreference = $prevEap
if (-not $hasCommit) {
    git -C $x11Src fetch --depth 1 origin $PinnedCommit
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
git -C $x11Src checkout --force $PinnedCommit
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
git -C $x11Src submodule update --init --depth 1 --jobs 8
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$cppRoot = Join-Path $x11Src 'lorie\src\main\cpp'
$aegisCppDir = (Join-Path $root 'android\app\src\main\cpp') -replace '\\', '/'
$aegisMainSrc = "$aegisCppDir/aegis_xlorie_main.c"
$aegisInputSrc = "$aegisCppDir/aegis_xlorie_input.c"

# 1. Idempotent minimal patches to upstream termux-x11 (outside repo):
#    (a) Expose LorieBuffer_getFd() in buffer.c for zero-copy DRI3 DMA-BUF pass-through
$bufC = Join-Path $cppRoot 'lorie\buffer.c'
$bc = Get-Content -Raw $bufC
if ($bc -notmatch 'LorieBuffer_getFd') {
    $bc += @"

int LorieBuffer_getFd(LorieBuffer* buffer, off_t* outOffset, bool* outImported) {
    if (!buffer) return -1;
    if (outOffset) *outOffset = buffer->offset;
    if (outImported) *outImported = buffer->importedFd;
    return buffer->fd;
}
"@
    Set-Content -Path $bufC -Value $bc -NoNewline
    Write-Host ">>> Patched lorie/buffer.c (LorieBuffer_getFd)" -ForegroundColor Cyan
}

#    (b0) Fix upstream 0-indexed button map bug in lorieTouchProc (Xorg button maps are 1-indexed)
$initInC = Join-Path $cppRoot 'lorie\xserver\InitInput.c'
$ii = Get-Content -Raw $initInC
if ($ii -match 'map\[0\]\s*=\s*1;') {
    $ii = $ii -replace 'map\[0\]\s*=\s*1;', 'map[1] = 1;'
    Set-Content -Path $initInC -Value $ii -NoNewline
    Write-Host ">>> Patched lorie/xserver/InitInput.c (lorieTouchProc map[1] = 1)" -ForegroundColor Cyan
}

#    (b) Expose initial mode + DPI + vsync/resize/input hooks + ddxReady hook + fix upstream mmHeight bug in InitOutput.c
$initOutC = Join-Path $cppRoot 'lorie\xserver\InitOutput.c'
$io = Get-Content -Raw $initOutC
if ($io -notmatch 'aegis_xlorie_set_initial_mode') {
    $io = $io -replace '(void ddxReady\(void\) \{)', @"
extern void aegis_xlorie_on_ready(void) __attribute__((weak));
extern bool aegis_xlorie_take_pending_resize(uint32_t *w, uint32_t *h, uint32_t *hz, uint32_t *dpi) __attribute__((weak));
extern void aegis_xlorie_register_input_fds(void) __attribute__((weak));
static int g_aegis_vsync_fd = -1;
static int g_aegis_resize_fd = -1;
static Bool lorieRedraw(ClientPtr pClient, void *closure);

void aegis_xlorie_set_initial_mode(uint32_t width, uint32_t height, uint32_t fps) {
    if (width >= 320 && width <= 4096) lorieScreen.root.width = width;
    if (height >= 240 && height <= 4096) lorieScreen.root.height = height;
    if (fps >= 30 && fps <= 240) lorieScreen.root.framerate = fps;
}

void aegis_xlorie_set_dpi(uint32_t dpi) {
    if (dpi >= 72 && dpi <= 384) monitorResolution = (int)dpi;
}

void aegis_xlorie_set_vsync_fd(int fd) {
    g_aegis_vsync_fd = fd;
}

void aegis_xlorie_set_resize_fd(int fd) {
    g_aegis_resize_fd = fd;
}

static void aegisVsyncNotifyCallback(int fd, int __unused ready, void __unused *data) {
    uint64_t dummy = 0;
    ssize_t r = read(fd, &dummy, sizeof(dummy));
    (void)r;
    if (pScreenPtr) {
        QueueWorkProc(lorieRedraw, NULL, NULL);
    }
}

static void aegisResizeNotifyCallback(int fd, int __unused ready, void __unused *data) {
    uint64_t dummy = 0;
    ssize_t r = read(fd, &dummy, sizeof(dummy));
    (void)r;
    uint32_t w = 0, h = 0, hz = 0, dpi = 0;
    if (!pScreenPtr || !aegis_xlorie_take_pending_resize ||
        !aegis_xlorie_take_pending_resize(&w, &h, &hz, &dpi)) {
        return;
    }
    int prev_dpi = monitorResolution;
    if (dpi >= 72 && dpi <= 384) {
        monitorResolution = (int)dpi;
    }
    if (pScreenPtr->width == (int)w && pScreenPtr->height == (int)h &&
        pvfb->root.framerate == hz && prev_dpi != monitorResolution) {
        CARD32 mmW = (CARD32)(((double)w) * 25.4 / monitorResolution + 0.5);
        CARD32 mmH = (CARD32)(((double)h) * 25.4 / monitorResolution + 0.5);
        RRScreenSizeSet(pScreenPtr, (CARD16)w, (CARD16)h, mmW, mmH);
    } else {
        lorieConfigureNotify((int)w, (int)h, (int)hz, 0, NULL);
    }
    if (pvfb && pvfb->state) {
        pvfb->state->drawRequested = TRUE;
        QueueWorkProc(lorieRedraw, NULL, NULL);
        lorieWakeRenderer();
    }
}

`$1
    if (aegis_xlorie_on_ready) aegis_xlorie_on_ready();
"@
    $io = $io -replace '(SetNotifyFd\(eventFd, lorieWorkingQueueCallback, X_NOTIFY_READ, NULL\);)', "`$1`n    if (g_aegis_vsync_fd >= 0) SetNotifyFd(g_aegis_vsync_fd, aegisVsyncNotifyCallback, X_NOTIFY_READ, NULL);`n    if (g_aegis_resize_fd >= 0) SetNotifyFd(g_aegis_resize_fd, aegisResizeNotifyCallback, X_NOTIFY_READ, NULL);`n    if (aegis_xlorie_register_input_fds) aegis_xlorie_register_input_fds();"
    # Fix upstream termux-x11 bug where mmHeight mistakenly used mode->mode.width instead of mode->mode.height!
    $io = $io -replace 'mmHeight = \(\(double\) \(mode->mode\.width\)\) \* 25\.4 / monitorResolution;', 'mmHeight = ((double) (mode->mode.height)) * 25.4 / monitorResolution;'
    # Standard Xorg RandR 1.2 order: resize screen/root window first, then update output mode + CRTC, then RRTellChanged
    $io = $io -replace 'RROutputSetModes\(output, &mode, 1, 0\);\r?\n(\s*)RRCrtcNotify\(RRFirstEnabledCrtc\(pScreen\), mode, 0, 0, RR_Rotate_0, NULL, 1, &output\);\r?\n\s*RRScreenSizeSet\(pScreen, mode->mode\.width, mode->mode\.height, mmWidth, mmHeight\);', "RRScreenSizeSet(pScreen, mode->mode.width, mode->mode.height, mmWidth, mmHeight);`n`$1RROutputSetModes(output, &mode, 1, 0);`n`$1RRCrtcNotify(RRFirstEnabledCrtc(pScreen), mode, 0, 0, RR_Rotate_0, NULL, 1, &output);`n`$1RRTellChanged(pScreen);"
    if ($io -notmatch 'RRTellChanged\(pScreen\);') {
        throw "Failed to patch lorieConfigureNotify RandR 1.2 order in InitOutput.c"
    }
    # Preserve exact even display width in lorieCvt() instead of libxcvt's 8-pixel CRT floor / 1360->1366 adjustment (keeps 1:1 NEON blit!)
    $io = $io -replace '(modeinfo\.hTotal\s+=\s+info->htotal;)', "`$1`n    if (width > 0 && modeinfo.width != (CARD16)width) {`n        int diff = width - (int)modeinfo.width;`n        modeinfo.width = (CARD16)width;`n        modeinfo.hSyncStart += diff;`n        modeinfo.hSyncEnd += diff;`n        modeinfo.hTotal += diff;`n        snprintf(name, sizeof name, `"%dx%d`", width, height);`n        modeinfo.nameLength = strlen(name);`n    }"
    Set-Content -Path $initOutC -Value $io -NoNewline
    Write-Host ">>> Patched lorie/xserver/InitOutput.c (initial_mode + dpi + vsync_fd + resize_fd + mmHeight + RandR 1.2 order + on_ready)" -ForegroundColor Cyan
}

#    (c) Append standalone headless PIE target `aegis_xlorie` into recipes/xserver.cmake
$xserverCmake = Join-Path $cppRoot 'recipes\xserver.cmake'
$xc = Get-Content -Raw $xserverCmake
if ($xc -notmatch 'add_executable\(aegis_xlorie') {
    $xc += @"

# === AegisBox Standalone Headless 16KB PIE Target (GPLv3 process-isolated, zero JNI) ===
add_executable(aegis_xlorie
        "$aegisMainSrc"
        "$aegisInputSrc"
        "xserver/mi/miinitext.c"
        "xserver/hw/xquartz/keysym2ucs.c"
        "libxcvt/lib/libxcvt.c"
        "lorie/shm/shmem.c"
        "lorie/xserver/InitOutput.c"
        "lorie/xserver/InitInput.c"
        "lorie/xserver/InputXKB.c"
        "lorie/buffer.c"
        "lorie/workqueue.cpp")
target_include_directories(aegis_xlorie PRIVATE `${inc} "libxcvt/include" "lorie" "$aegisCppDir")
target_compile_options(aegis_xlorie PRIVATE `${compile_options} `$<`$<COMPILE_LANGUAGE:C>:`${c_only_compile_options}> `$<`$<COMPILE_LANGUAGE:CXX>:-fno-exceptions;-fno-rtti>)
target_link_options(aegis_xlorie PRIVATE "-pie" "-nostdlib++" "-Wl,--as-needed" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
target_link_libraries(aegis_xlorie "-Wl,--whole-archive" `${XSERVER_LIBS} "-Wl,--no-whole-archive" android log m z EGL GLESv2)
target_apply_patch(aegis_xlorie "`${CMAKE_CURRENT_SOURCE_DIR}/xserver" "`${CMAKE_CURRENT_SOURCE_DIR}/patches/xserver.patch")
target_apply_patch(aegis_xlorie "`${CMAKE_CURRENT_SOURCE_DIR}/libepoxy" "`${CMAKE_CURRENT_SOURCE_DIR}/patches/libepoxy.patch")
"@
    Set-Content -Path $xserverCmake -Value $xc -NoNewline
    Write-Host ">>> Added standalone aegis_xlorie PIE target to recipes/xserver.cmake" -ForegroundColor Cyan
}

# 2. Cross-compile for both arm64-v8a and x86_64 with NDK r28c CMake toolchain + 16KB ELF alignment
$toolchain = "$env:ANDROID_NDK_HOME\build\cmake\android.toolchain.cmake"
$readelf = "$ndkBin\llvm-readelf.exe"
$stripExe = "$ndkBin\llvm-strip.exe"

foreach ($abi in @('arm64-v8a', 'x86_64')) {
    $buildDir = Join-Path $ThirdPartyDir "build-xlorie-$abi"
    if ($Clean) { Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $buildDir }

    Write-Host ">>> [$abi] Configuring & building headless 16KB PIE aegis_xlorie..." -ForegroundColor Cyan
    & $cmakeExe -S $cppRoot -B $buildDir -G Ninja `
        "-DCMAKE_TOOLCHAIN_FILE=$toolchain" `
        "-DCMAKE_MAKE_PROGRAM=$ninjaExe" `
        "-DANDROID_ABI=$abi" `
        "-DANDROID_PLATFORM=android-33" `
        "-DCMAKE_BUILD_TYPE=Release" `
        "-DCMAKE_C_FLAGS=-O2 -fPIE" `
        "-DCMAKE_EXE_LINKER_FLAGS=-pie -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & $cmakeExe --build $buildDir --target aegis_xlorie --parallel
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $outBin = Join-Path $buildDir 'aegis_xlorie'
    $jniDstDir = Join-Path $root "android\app\src\main\jniLibs\$abi"
    New-Item -ItemType Directory -Force -Path $jniDstDir | Out-Null
    $jniDst = Join-Path $jniDstDir 'libaegis_xlorie.so'
    Copy-Item $outBin $jniDst -Force
    & $stripExe --strip-unneeded $jniDst

    $loads = & $readelf -l $jniDst | Select-String '^\s*LOAD\s'
    $bad = $loads | Where-Object { $_ -notmatch '0x(4000|10000)\s*$' }
    $interp = & $readelf -l $jniDst | Select-String 'INTERP'
    $sizeKb = [math]::Round((Get-Item $jniDst).Length / 1024, 1)
    Write-Host ("  ELF 16KB check [$abi/libaegis_xlorie.so]: {0} KB, LOADs={1}, non-16KB={2}, INTERP={3}" -f $sizeKb, $loads.Count, $bad.Count, $interp.Count) -ForegroundColor Green
    if ($bad.Count -gt 0) { throw "16KB alignment check FAILED on $jniDst" }
    if ($interp.Count -eq 0) { throw "PT_INTERP missing on $jniDst" }
}
Write-Host ">>> Standalone headless 16KB PIE libaegis_xlorie.so built cleanly for arm64-v8a & x86_64!" -ForegroundColor Green
