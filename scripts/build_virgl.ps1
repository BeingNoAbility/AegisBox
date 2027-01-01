<#
.SYNOPSIS
  Cross-compile upstream libepoxy + virglrenderer (VirGL EGL/GLES + Venus Vulkan) for Android NDK r28
  as standalone 16KB-aligned PIE binaries (`jniLibs/<abi>/libaegis_virgl.so`) for arm64-v8a & x86_64.
#>
param(
    [string]$ThirdPartyDir = "C:\Workspace\aegis-thirdparty",
    [switch]$Clean
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

if (-not $env:ANDROID_NDK_HOME) {
    $env:ANDROID_NDK_HOME = "C:\Workspace\android-sdk\ndk\28.2.13676358"
}
$ndkBin = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin"
$ninjaExe = (Get-ChildItem 'C:\Workspace\android-sdk\cmake' -Recurse -Filter 'ninja.exe' | Select-Object -First 1).FullName
if (-not $ninjaExe) { throw "ninja.exe not found under Android SDK cmake" }
$env:PATH = "$(Split-Path -Parent $ninjaExe);C:\Users\Agent\AppData\Local\Programs\Python\Python312\Scripts;$env:PATH"

$mesonExe = (Get-Command meson -ErrorAction Stop).Source
$pkgCfgBat = Join-Path $ThirdPartyDir 'cross_pkg_config.bat'
$pkgCfgPy = Join-Path $root 'scripts\cross_pkg_config.py'
Set-Content -Path $pkgCfgBat -Encoding ASCII -Value "@echo off`r`npython `"$pkgCfgPy`" %*"

# 1. Ensure upstream repos exist at pinned verified commits (reproducible supply chain)
$EpoxyCommit = 'd1f952c4565c389d82fd1657153e84e050f35b27'
$VirglCommit = '0ac77b273e0ae134a215a870962a7685865c49c3'
New-Item -ItemType Directory -Force -Path $ThirdPartyDir | Out-Null
$epoxySrc = Join-Path $ThirdPartyDir 'libepoxy'
$virglSrc = Join-Path $ThirdPartyDir 'virglrenderer'
if (-not (Test-Path $epoxySrc)) {
    git clone https://github.com/anholt/libepoxy.git $epoxySrc
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
git -C $epoxySrc checkout --force $EpoxyCommit
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if (-not (Test-Path $virglSrc)) {
    git clone https://gitlab.freedesktop.org/virgl/virglrenderer.git $virglSrc
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
# Reset virglrenderer tracked files to clean pinned commit before re-applying idempotent Android patches
git -C $virglSrc checkout --force $VirglCommit
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2. Apply minimal idempotent Android NDK patches to upstream virglrenderer:
#    (a) Enable Android surfaceless EGL without requiring Linux libgbm
#    (b) Set PR_SET_DUMPABLE=0 on startup + chmod(0666) socket & listen(16) so Lane A UID 60000+id connects cleanly
$mesonBuildPath = Join-Path $virglSrc 'meson.build'
$mb = Get-Content -Raw $mesonBuildPath
if ($mb -match 'if with_host_windows or with_host_darwin\r?\n') {
    $mb = $mb -replace 'if with_host_windows or with_host_darwin(\r?\n)', 'if with_host_windows or with_host_darwin or with_host_android$1'
    Set-Content -Path $mesonBuildPath -Value $mb -NoNewline
    Write-Host ">>> Patched virglrenderer/meson.build for Android surfaceless EGL" -ForegroundColor Cyan
}

$vtestSrvPath = Join-Path $virglSrc 'vtest\vtest_server.c'
$vs = Get-Content -Raw $vtestSrvPath
if ($vs -notmatch 'PR_SET_DUMPABLE') {
    $vs = $vs -replace '#include <string\.h>', "#include <string.h>`n#include <errno.h>`n#include <sys/stat.h>`n#ifdef __ANDROID__`n#include <sys/prctl.h>`n#endif"
    $vs = $vs -replace 'vtest_server_getenv\(\);', "#ifdef __ANDROID__`n   prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);`n#endif`n   vtest_server_getenv();"
    $vs = $vs -replace 'if \(listen\(server\.socket, 1\) < 0\)\{', "chmod(un.sun_path, 0666);`n   if (listen(server.socket, 16) < 0){"
    # Handle transient EINTR/EAGAIN/ECONNABORTED on accept() without crashing the VirGL server!
    $vs = $vs -replace '(?s)int new_fd = accept\(server\.socket, NULL, NULL\);\r?\n\s*if \(new_fd < 0\) \{\r?\n\s*perror\("Failed to accept socket\."\);\r?\n\s*exit\(1\);\r?\n\s*\}', @"
int new_fd = accept(server.socket, NULL, NULL);
      if (new_fd < 0) {
         if (errno == EINTR || errno == EAGAIN || errno == ECONNABORTED)
            return;
         perror("Failed to accept socket.");
         exit(1);
      }
"@
    # Re-arm PR_SET_PDEATHSIG(SIGKILL) + orig_ppid race check inside every forked worker child!
    # (PR_SET_PDEATHSIG is cleared across fork(), so without this `kill -9 aegisd` leaves orphaned Root workers!)
    $vs = $vs -replace '(?s)static pid_t vtest_server_fork\(void\)\r?\n\{\r?\n\s*pid_t pid = fork\(\);\r?\n\r?\n\s*if \(pid == 0\) \{', @"
static pid_t vtest_server_fork(void)
{
   pid_t orig_ppid = getpid();
   pid_t pid = fork();

   if (pid == 0) {
#ifdef __ANDROID__
      prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
      prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
      if (getppid() != orig_ppid) _exit(1);
#endif
"@
    Set-Content -Path $vtestSrvPath -Value $vs -NoNewline
    Write-Host ">>> Patched virglrenderer/vtest/vtest_server.c (PR_SET_DUMPABLE=0, post-fork PDEATHSIG, transient accept, 0666/16)" -ForegroundColor Cyan
}

#    (c) Allow Android surfaceless EGL (HAVE_EPOXY_EGL_H without ENABLE_GBM) in vrend_winsys.c
$winsysPath = Join-Path $virglSrc 'src\vrend\vrend_winsys.c'
$ws = Get-Content -Raw $winsysPath
if ($ws -notmatch 'defined\(HAVE_EPOXY_EGL_H\)\s*\r?\n\s*\(void\)preferred_fd') {
    $ws = $ws -replace '(?s)(#ifdef ENABLE_GBM.*?use_context = CONTEXT_EGL;\r?\n)#else\r?\n(\s*\(void\)preferred_fd;)', "`$1#elif defined(HAVE_EPOXY_EGL_H)`n      (void)preferred_fd;`n      egl = virgl_egl_init(EGL_DEFAULT_DISPLAY, flags & VIRGL_RENDERER_USE_SURFACELESS,`n                           flags & VIRGL_RENDERER_USE_GLES);`n      if (!egl)`n         return -1;`n      use_context = CONTEXT_EGL;`n#else`n`$2"
    $ws = $ws -replace '(?s)void vrend_winsys_cleanup\(void\)\r?\n\{\r?\n#ifdef ENABLE_GBM\r?\n(.*?)if \(gbm\) \{\r?\n\s*virgl_gbm_fini\(gbm\);\r?\n\s*gbm = NULL;\r?\n\s*\}', "void vrend_winsys_cleanup(void)`n{`n#ifdef HAVE_EPOXY_EGL_H`n`$1#ifdef ENABLE_GBM`n      if (gbm) {`n         virgl_gbm_fini(gbm);`n         gbm = NULL;`n      }`n#endif"
    Set-Content -Path $winsysPath -Value $ws -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_winsys.c for non-GBM Android EGL" -ForegroundColor Cyan
}

#    (d) Android EGL compatibility in vrend_winsys_egl.c:
#        - Allow Android EGL 1.4/1.5 without requiring EGL_KHR_surfaceless_context / EGL_KHR_create_context strings
#        - Automatically fall back to a 1x1 Pbuffer surface when surfaceless eglMakeCurrent isn't supported
#        - Fall back to { EGL_CONTEXT_CLIENT_VERSION, 3/2, EGL_NONE } when EGL_CONTEXT_MINOR_VERSION_KHR is rejected
$eglWinsysPath = Join-Path $virglSrc 'src\vrend\vrend_winsys_egl.c'
$ew = Get-Content -Raw $eglWinsysPath
if ($ew -notmatch 'dummy_surface') {
    # Anchor strictly to `struct virgl_egl` so we NEVER inject a dead local variable into `virgl_egl_create_context`!
    $ew = $ew -replace '(EGLConfig egl_conf;\r?\n\s*EGLContext egl_ctx;)', "`$1`n   EGLSurface dummy_surface;"
    $ew = $ew -replace '(static bool virgl_egl_check_extensions\(struct virgl_egl \*egl\)\r?\n\{)', "`$1`n#ifdef __ANDROID__`n   (void)egl;`n   return true;`n#endif"
    $ew = $ew -replace 'egl->egl_ctx = eglCreateContext\(egl->egl_display, egl->egl_conf, EGL_NO_CONTEXT,\r?\n\s*ctx_att\);', @"
static const EGLint ctx_att_gles3[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
   egl->egl_ctx = gles ? eglCreateContext(egl->egl_display, egl->egl_conf, EGL_NO_CONTEXT, ctx_att_gles3) : EGL_NO_CONTEXT;
   if (!egl->egl_ctx)
      egl->egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, EGL_NO_CONTEXT, ctx_att);
"@
    $ew = $ew -replace 'eglMakeCurrent\(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE,\r?\n\s*egl->egl_ctx\);', @"
egl->dummy_surface = EGL_NO_SURFACE;
   if (!eglMakeCurrent(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, egl->egl_ctx)) {
      static const EGLint pbuf_att[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
      egl->dummy_surface = eglCreatePbufferSurface(egl->egl_display, egl->egl_conf, pbuf_att);
      if (egl->dummy_surface == EGL_NO_SURFACE ||
          !eglMakeCurrent(egl->egl_display, egl->dummy_surface, egl->dummy_surface, egl->egl_ctx)) {
         virgl_error("Failed to make Android EGL context current (surfaceless & 1x1 pbuffer)\n");
         goto fail;
      }
   }
"@
    $ew = $ew -replace 'eglDestroyContext\(egl->egl_display, egl->egl_ctx\);', "if (egl->dummy_surface != EGL_NO_SURFACE) eglDestroySurface(egl->egl_display, egl->dummy_surface);`n   eglDestroyContext(egl->egl_display, egl->egl_ctx);"
    $ew = $ew -replace 'egl_ctx = eglCreateContext\(egl->egl_display,\r?\n\s*egl->egl_conf,\r?\n\s*vparams->shared \? eglGetCurrentContext\(\) : EGL_NO_CONTEXT,\r?\n\s*ctx_att\);\r?\n\s*return \(virgl_renderer_gl_context\)egl_ctx;', @"
EGLContext share_ctx = vparams->shared ? eglGetCurrentContext() : EGL_NO_CONTEXT;
   egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, share_ctx, ctx_att);
   if (egl_ctx == EGL_NO_CONTEXT) {
      EGLint fallback_att[] = { EGL_CONTEXT_CLIENT_VERSION, vparams->major_ver >= 3 ? 3 : 2, EGL_NONE };
      egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, share_ctx, fallback_att);
      if (egl_ctx == EGL_NO_CONTEXT && fallback_att[1] > 2) {
         fallback_att[1] = 2;
         egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, share_ctx, fallback_att);
      }
   }
   return (virgl_renderer_gl_context)egl_ctx;
"@
    $ew = $ew -replace 'return eglMakeCurrent\(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE,\r?\n\s*egl_ctx\) \? 0 : -1;', "EGLSurface surf = (egl_ctx == EGL_NO_CONTEXT) ? EGL_NO_SURFACE : egl->dummy_surface;`n   return eglMakeCurrent(egl->egl_display, surf, surf, egl_ctx) ? 0 : -1;"
    Set-Content -Path $eglWinsysPath -Value $ew -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_winsys_egl.c for universal Android EGL (1x1 Pbuffer + GLES3 fallback)" -ForegroundColor Cyan
}

#    (e1) Clear feat_dual_src_blend on Android GLES (src/vrend/vrend_renderer.c):
#         Fixes Qualcomm Adreno GLES "Output fsout_c1 location or component exceeds max allowed"
#         crash and upstream GLES !write_all_cbufs MRT missing layout(location) bug.
#    (e2) Fix upstream swapped sRGB blit feature flags (src/vrend/vrend_renderer.c).
$vrendRendererPath = Join-Path $virglSrc 'src\vrend\vrend_renderer.c'
$vr = Get-Content -Raw $vrendRendererPath
$vrChanged = $false
if ($vr -notmatch 'clear_feature\(feat_dual_src_blend\);') {
    $patE1 = '(if \(!vrend_winsys_has_gl_colorspace\(\)\)\r?\n\s*clear_feature\(feat_srgb_write_control\)\s*;)'
    $mE1 = [regex]::Matches($vr, $patE1)
    if ($mE1.Count -ne 1) { throw "Patch (e1) anchor in vrend_renderer.c expected 1 match, got $($mE1.Count)" }
    $vr = [regex]::Replace($vr, $patE1, "`$1`n#ifdef __ANDROID__`n   if (vrend_state.use_gles)`n      clear_feature(feat_dual_src_blend);`n#endif")
    $vrChanged = $true
}
if ($vr -notmatch 'clear_feature\(feat_dual_src_blend\);') {
    throw "Patch (e1) verification failed in vrend_renderer.c"
}

if ($vr -notmatch 'blit_info\.has_srgb_write_control = has_feature\(feat_srgb_write_control\);') {
    $patE2 = 'blit_info\.has_srgb_write_control = has_feature\(feat_texture_srgb_decode\);\r?\n\s*blit_info\.has_texture_srgb_decode = has_feature\(feat_srgb_write_control\);'
    $mE2 = [regex]::Matches($vr, $patE2)
    if ($mE2.Count -ne 1) { throw "Patch (e2) anchor in vrend_renderer.c expected 1 match, got $($mE2.Count)" }
    $vr = [regex]::Replace($vr, $patE2, "blit_info.has_srgb_write_control = has_feature(feat_srgb_write_control);`n      blit_info.has_texture_srgb_decode = has_feature(feat_texture_srgb_decode);")
    $vrChanged = $true
}
if (($vr -notmatch 'blit_info\.has_srgb_write_control = has_feature\(feat_srgb_write_control\);') -or
    ($vr -notmatch 'blit_info\.has_texture_srgb_decode = has_feature\(feat_texture_srgb_decode\);') -or
    ($vr -match 'blit_info\.has_srgb_write_control = has_feature\(feat_texture_srgb_decode\);')) {
    throw "Patch (e2) verification failed in vrend_renderer.c"
}
if ($vrChanged) {
    Set-Content -Path $vrendRendererPath -Value $vr -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_renderer.c (e1: clear feat_dual_src_blend on Android GLES, e2: fix swapped sRGB blit flags)" -ForegroundColor Cyan
}

#    (e3) Guard & unbind current EGLContext on teardown (src/vrend/vrend_winsys_egl.c)
$ew = Get-Content -Raw $eglWinsysPath
$ewChanged = $false
if ($ew -notmatch 'if \(eglGetCurrentContext\(\) == egl_ctx\)') {
    $patE3a = 'void virgl_egl_destroy_context\(struct virgl_egl \*egl, virgl_renderer_gl_context virglctx\)\r?\n\{\r?\n\s*EGLContext egl_ctx = \(EGLContext\)virglctx;\r?\n\s*eglDestroyContext\(egl->egl_display, egl_ctx\);\r?\n\}'
    $mE3a = [regex]::Matches($ew, $patE3a)
    if ($mE3a.Count -ne 1) { throw "Patch (e3a) virgl_egl_destroy_context anchor expected 1 match, got $($mE3a.Count)" }
    $repE3a = "void virgl_egl_destroy_context(struct virgl_egl *egl, virgl_renderer_gl_context virglctx)`n{`n   EGLContext egl_ctx = (EGLContext)virglctx;`n   if (!egl || egl_ctx == EGL_NO_CONTEXT)`n      return;`n   if (eglGetCurrentContext() == egl_ctx)`n      eglMakeCurrent(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);`n   eglDestroyContext(egl->egl_display, egl_ctx);`n}"
    $ew = [regex]::Replace($ew, $patE3a, $repE3a)
    $ewChanged = $true
}
if (($ew -notmatch 'if \(!egl \|\| egl_ctx == EGL_NO_CONTEXT\)') -or
    ($ew -notmatch 'if \(eglGetCurrentContext\(\) == egl_ctx\)')) {
    throw "Patch (e3a) verification failed in vrend_winsys_egl.c"
}

if ($ew -notmatch 'if \(egl->egl_ctx != EGL_NO_CONTEXT\) eglDestroyContext\(egl->egl_display, egl->egl_ctx\);') {
    $patE3b = '(?m)^([ \t]*)eglDestroyContext\(egl->egl_display, egl->egl_ctx\);'
    $mE3b = [regex]::Matches($ew, $patE3b)
    if ($mE3b.Count -ne 1) { throw "Patch (e3b) virgl_egl_destroy anchor expected 1 match, got $($mE3b.Count)" }
    $ew = [regex]::Replace($ew, $patE3b, '${1}if (egl->egl_ctx != EGL_NO_CONTEXT) eglDestroyContext(egl->egl_display, egl->egl_ctx);')
    $ewChanged = $true
}
if ($ew -notmatch 'if \(egl->egl_ctx != EGL_NO_CONTEXT\) eglDestroyContext\(egl->egl_display, egl->egl_ctx\);') {
    throw "Patch (e3b) verification failed in vrend_winsys_egl.c"
}
if ($ewChanged) {
    Set-Content -Path $eglWinsysPath -Value $ew -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_winsys_egl.c (e3: guard & unbind current EGLContext on teardown)" -ForegroundColor Cyan
}

# 3. Cross-compile for both arm64-v8a and x86_64
$targets = @(
    @{ Abi = 'arm64-v8a'; Triple = 'aarch64-linux-android33'; CpuFamily = 'aarch64'; Cpu = 'armv8-a' },
    @{ Abi = 'x86_64';    Triple = 'x86_64-linux-android33';  CpuFamily = 'x86_64';  Cpu = 'x86_64'  }
)

$readelf = "$ndkBin\llvm-readelf.exe"

foreach ($t in $targets) {
    $abi = $t.Abi
    $stage = Join-Path $ThirdPartyDir "stage-$abi"
    $epoxyBuild = Join-Path $ThirdPartyDir "build-epoxy-$abi"
    $virglBuild = Join-Path $ThirdPartyDir "build-virgl-$abi"
    if ($Clean) {
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $stage, $epoxyBuild, $virglBuild
    }
    $stageUsr = Join-Path $stage 'usr'
    New-Item -ItemType Directory -Force -Path "$stageUsr\lib\pkgconfig" | Out-Null

    $ccPath = ("$ndkBin\$($t.Triple)-clang.cmd") -replace '\\', '/'
    $cxxPath = ("$ndkBin\$($t.Triple)-clang++.cmd") -replace '\\', '/'
    $arPath = ("$ndkBin\llvm-ar.exe") -replace '\\', '/'
    $stripPath = ("$ndkBin\llvm-strip.exe") -replace '\\', '/'
    $pkgPath = $pkgCfgBat -replace '\\', '/'
    $stageFwd = $stageUsr -replace '\\', '/'

    $crossFile = Join-Path $ThirdPartyDir "cross-$abi.ini"
    @"
[binaries]
c = '$ccPath'
cpp = '$cxxPath'
ar = '$arPath'
strip = '$stripPath'
pkg-config = '$pkgPath'
pkgconfig = '$pkgPath'

[built-in options]
c_args = ['-fPIC', '-O2', '-I$stageFwd/include']
cpp_args = ['-fPIC', '-O2', '-I$stageFwd/include']
c_link_args = ['-L$stageFwd/lib', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']
cpp_link_args = ['-L$stageFwd/lib', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']

[host_machine]
system = 'android'
cpu_family = '$($t.CpuFamily)'
cpu = '$($t.Cpu)'
endian = 'little'
"@ | Set-Content -Path $crossFile -Encoding ASCII

    $env:PKG_CONFIG_LIBDIR = "$stageUsr\lib\pkgconfig"
    $env:PKG_CONFIG_PATH = "$stageUsr\lib\pkgconfig"

    Write-Host ">>> [$abi] Building static libepoxy (Android EGL/GLES)..." -ForegroundColor Cyan
    if (-not (Test-Path "$epoxyBuild\build.ninja")) {
        & $mesonExe setup $epoxyBuild $epoxySrc `
            --cross-file $crossFile `
            --prefix=/usr `
            --libdir=lib `
            --buildtype=release `
            --default-library=static `
            -Degl=yes -Dglx=no -Dx11=false -Dtests=false -Ddocs=false
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    & $mesonExe compile -C $epoxyBuild
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & $mesonExe install -C $epoxyBuild --destdir $stage
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    # Rewrite epoxy.pc prefix to staged cross prefix + link Android EGL/GLES libs
    $epoxyPc = "$stageUsr\lib\pkgconfig\epoxy.pc"
    if (Test-Path $epoxyPc) {
        $pcContent = Get-Content -Raw $epoxyPc
        $pcContent = $pcContent -replace '(?m)^prefix=.*$', "prefix=$stageFwd"
        if ($pcContent -notmatch '-lEGL') {
            $pcContent = $pcContent -replace '(Libs:.*)', '$1 -lEGL -lGLESv2 -ldl'
        }
        Set-Content -Path $epoxyPc -Value $pcContent -NoNewline
    }

    Write-Host ">>> [$abi] Building virglrenderer + virgl_test_server (VirGL EGL/GLES + Venus Vulkan)..." -ForegroundColor Cyan
    if (-not (Test-Path "$virglBuild\build.ninja")) {
        & $mesonExe setup $virglBuild $virglSrc `
            --cross-file $crossFile `
            --prefix=/usr `
            --libdir=lib `
            --buildtype=release `
            --default-library=static `
            -Dplatforms=egl `
            -Dvrend=true `
            -Dvenus=true `
            -Dvulkan-dload=true `
            -Drender-server-mode=thread `
            -Drender-server-worker=thread `
            -Dcheck-gl-errors=false `
            -Dvideo=false `
            -Dtests=false
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    & $mesonExe compile -C $virglBuild vtest/virgl_test_server
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $outBin = Join-Path $virglBuild 'vtest\virgl_test_server'
    $jniDstDir = Join-Path $root "android\app\src\main\jniLibs\$abi"
    New-Item -ItemType Directory -Force -Path $jniDstDir | Out-Null
    $jniDst = Join-Path $jniDstDir 'libaegis_virgl.so'
    Copy-Item $outBin $jniDst -Force

    # Verify 16KB ELF alignment & PIE executable
    $loads = & $readelf -l $jniDst | Select-String '^\s*LOAD\s'
    $bad = $loads | Where-Object { $_ -notmatch '0x4000\s*$' }
    $interp = & $readelf -l $jniDst | Select-String 'INTERP'
    Write-Host ("  ELF 16KB check [$abi/libaegis_virgl.so]: LOADs={0}, non-16KB={1}, INTERP={2}" -f $loads.Count, $bad.Count, $interp.Count) -ForegroundColor Green
    if ($bad.Count -gt 0) { throw "16KB alignment check FAILED on $jniDst" }
    if ($interp.Count -eq 0) { throw "PT_INTERP missing on $jniDst" }
}
Write-Host ">>> Upstream virglrenderer (VirGL + Venus) built cleanly for arm64-v8a & x86_64!" -ForegroundColor Green
