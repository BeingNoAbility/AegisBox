<#
.SYNOPSIS
  Cross-compile upstream libepoxy + virglrenderer (VirGL EGL/GLES + Venus Vulkan) for Android NDK r28
  as standalone 16KB-aligned PIE binaries (`jniLibs/<abi>/libaegis_virgl.so`) for arm64-v8a & x86_64.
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
$ninjaExe = if (Test-Path $sdkCmakeDir) {
    (Get-ChildItem $sdkCmakeDir -Recurse -Filter 'ninja.exe' -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
} else { $null }
if (-not $ninjaExe) {
    $ninjaCmd = Get-Command ninja -ErrorAction SilentlyContinue
    if ($ninjaCmd) { $ninjaExe = $ninjaCmd.Source }
}
if (-not $ninjaExe) { throw "ninja.exe not found under '$sdkCmakeDir' or PATH" }
$env:PATH = "$(Split-Path -Parent $ninjaExe);$env:PATH"
if (-not (Get-Command meson -ErrorAction SilentlyContinue)) {
    $pyScripts = Get-ChildItem (Join-Path $env:LOCALAPPDATA 'Programs\Python\Python*\Scripts') -Directory -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
    if ($pyScripts) { $env:PATH = "$($pyScripts.FullName);$env:PATH" }
}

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

#    (e1) Keyed dual_src_blend on Android GLES (vrend_renderer.c, vrend_shader.h, vrend_shader.c):
#         Runtime-probe GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT and key EXT_blend_func_extended +
#         layout(location = 0, index = 0/1) on active dual-source blending without breaking GLES MRT
#         or write_all_cbufs shaders.
#    (e2) Fix upstream swapped sRGB blit feature flags (src/vrend/vrend_renderer.c).
#    (e4) Enable use_integer() on Android GLES (fixes invisible Skia text/icons on Adreno/PowerVR).
#    (e5) Fix vrend_format_is_emulated_alpha() for GL_R8-emulated A8_UNORM/A16_UNORM on GLES.
#    (e6) Invalidate stale vrend_texture swizzle/level/sRGB cache after vrend_renderer_blit_gl().
#    (e7) Enable GLES 3.2 core + GL_OES_texture_buffer for arb_or_gles_ext_texture_buffer.
#    (e8) Fix glVertexBindingDivisor passing attribute index i instead of vertex_buffer_index.
$vrendRendererPath = Join-Path $virglSrc 'src\vrend\vrend_renderer.c'
$vr = Get-Content -Raw $vrendRendererPath
$vrChanged = $false
if ($vr -notmatch 'GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT') {
    $patE1a = '(if \(!vrend_winsys_has_gl_colorspace\(\)\)\r?\n\s*clear_feature\(feat_srgb_write_control\)\s*;)'
    $mE1a = [regex]::Matches($vr, $patE1a)
    if ($mE1a.Count -ne 1) { throw "Patch (e1a) anchor in vrend_renderer.c expected 1 match, got $($mE1a.Count)" }
    $repE1a = "`$1`n#ifdef __ANDROID__`n   if (vrend_state.use_gles && has_feature(feat_dual_src_blend)) {`n      GLint max_dual_src = 0;`n#ifdef GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT`n      glGetIntegerv(GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT, &max_dual_src);`n#else`n      glGetIntegerv(0x88FC, &max_dual_src);`n#endif`n      if (max_dual_src < 1)`n         clear_feature(feat_dual_src_blend);`n   }`n#endif"
    $vr = [regex]::Replace($vr, $patE1a, $repE1a)
    $vrChanged = $true
}
if (($vr -notmatch 'GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT') -or
    ($vr -notmatch 'if \(max_dual_src < 1\)') -or
    ($vr -notmatch 'clear_feature\(feat_dual_src_blend\);')) {
    throw "Patch (e1a) verification failed in vrend_renderer.c"
}

if ($vr -notmatch 'key->fs\.dual_src_blend = util_blend_state_is_dual\(&sub_ctx->blend_state, 0\);') {
    $patE1c = '(if \(vrend_state\.use_gles && can_emulate_logicop\(sub_ctx->blend_state\.logicop_func\)\) \{\r?\n\s*key->fs\.logicop_enabled = sub_ctx->blend_state\.logicop_enable;\r?\n\s*key->fs\.logicop_func = sub_ctx->blend_state\.logicop_func;\r?\n\s*\})'
    $mE1c = [regex]::Matches($vr, $patE1c)
    if ($mE1c.Count -ne 1) { throw "Patch (e1c) anchor in vrend_renderer.c expected 1 match, got $($mE1c.Count)" }
    $repE1c = "`$1`n      if (vrend_state.use_gles && has_feature(feat_dual_src_blend))`n         key->fs.dual_src_blend = util_blend_state_is_dual(&sub_ctx->blend_state, 0);"
    $vr = [regex]::Replace($vr, $patE1c, $repE1c)
    $vrChanged = $true
}
if ($vr -notmatch 'key->fs\.dual_src_blend = util_blend_state_is_dual\(&sub_ctx->blend_state, 0\);') {
    throw "Patch (e1c) verification failed in vrend_renderer.c"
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

if ($vr -notmatch 'if \(getenv\("VIRGL_USE_INTEGER"\)\)\r?\n\s*return true;\r?\n#ifdef __ANDROID__') {
    $patE4 = '(static bool use_integer\(void\) \{\r?\n\s*if \(getenv\("VIRGL_USE_INTEGER"\)\)\r?\n\s*return true;)'
    $mE4 = [regex]::Matches($vr, $patE4)
    if ($mE4.Count -ne 1) { throw "Patch (e4) anchor in vrend_renderer.c expected 1 match, got $($mE4.Count)" }
    $vr = [regex]::Replace($vr, $patE4, "`$1`n#ifdef __ANDROID__`n   if (vrend_state.use_gles)`n      return true;`n#endif")
    $vrChanged = $true
}
if ($vr -notmatch 'if \(getenv\("VIRGL_USE_INTEGER"\)\)\r?\n\s*return true;\r?\n#ifdef __ANDROID__\r?\n\s*if \(vrend_state\.use_gles\)\r?\n\s*return true;\r?\n#endif') {
    throw "Patch (e4) verification failed in vrend_renderer.c"
}

if ($vr -notmatch 'return tex_conv_table\[format\]\.glformat == GL_RED;') {
    $patE5 = 'bool vrend_format_is_emulated_alpha\(enum virgl_formats format\)\r?\n\{\r?\n\s*if \(vrend_state\.use_gles \|\| !vrend_state\.use_core_profile\)\r?\n\s*return false;\r?\n\s*return \(format == VIRGL_FORMAT_A8_UNORM \|\|\r?\n\s*format == VIRGL_FORMAT_A16_UNORM\);\r?\n\}'
    $mE5 = [regex]::Matches($vr, $patE5)
    if ($mE5.Count -ne 1) { throw "Patch (e5) anchor in vrend_renderer.c expected 1 match, got $($mE5.Count)" }
    $repE5 = "bool vrend_format_is_emulated_alpha(enum virgl_formats format)`n{`n   if (format == VIRGL_FORMAT_A8_UNORM ||`n       format == VIRGL_FORMAT_A16_UNORM)`n      return tex_conv_table[format].glformat == GL_RED;`n   return false;`n}"
    $vr = [regex]::Replace($vr, $patE5, $repE5)
    $vrChanged = $true
}
if (($vr -notmatch 'return tex_conv_table\[format\]\.glformat == GL_RED;') -or
    ($vr -match 'if \(vrend_state\.use_gles \|\| !vrend_state\.use_core_profile\)')) {
    throw "Patch (e5) verification failed in vrend_renderer.c"
}

if ($vr -notmatch 'blit_info\.src_view == src_res->gl_id && src_res->base\.target != PIPE_BUFFER') {
    $patE6 = '(vrend_renderer_blit_gl\(ctx, src_res, dst_res, &blit_info\);)'
    $mE6 = [regex]::Matches($vr, $patE6)
    if ($mE6.Count -ne 1) { throw "Patch (e6) anchor in vrend_renderer.c expected 1 match, got $($mE6.Count)" }
    $repE6 = "`$1`n      if (blit_info.src_view == src_res->gl_id && src_res->base.target != PIPE_BUFFER) {`n         struct vrend_texture *src_tex = (struct vrend_texture *)src_res;`n         src_tex->cur_swizzle[0] = src_tex->cur_swizzle[1] =`n            src_tex->cur_swizzle[2] = src_tex->cur_swizzle[3] = -1;`n         src_tex->cur_base = (GLuint)-1;`n         src_tex->cur_max = 10000;`n         src_tex->cur_srgb_decode = 0;`n      }"
    $vr = [regex]::Replace($vr, $patE6, $repE6)
    $vrChanged = $true
}
if (($vr -notmatch 'blit_info\.src_view == src_res->gl_id && src_res->base\.target != PIPE_BUFFER') -or
    ($vr -notmatch 'src_tex->cur_srgb_decode = 0;')) {
    throw "Patch (e6) verification failed in vrend_renderer.c"
}

if ($vr -notmatch 'FEAT\(arb_or_gles_ext_texture_buffer, 31, 32, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", "GL_OES_texture_buffer"\),') {
    $patE7 = 'FEAT\(arb_or_gles_ext_texture_buffer, 31, UNAVAIL, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", NULL\),'
    $mE7 = [regex]::Matches($vr, $patE7)
    if ($mE7.Count -ne 1) { throw "Patch (e7) anchor in vrend_renderer.c expected 1 match, got $($mE7.Count)" }
    $vr = [regex]::Replace($vr, $patE7, 'FEAT(arb_or_gles_ext_texture_buffer, 31, 32, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", "GL_OES_texture_buffer"),')
    $vrChanged = $true
}
if (($vr -notmatch 'FEAT\(arb_or_gles_ext_texture_buffer, 31, 32, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", "GL_OES_texture_buffer"\),') -or
    ($vr -match 'FEAT\(arb_or_gles_ext_texture_buffer, 31, UNAVAIL,')) {
    throw "Patch (e7) verification failed in vrend_renderer.c"
}

if ($vr -notmatch 'glVertexBindingDivisor\(ve->base\.vertex_buffer_index, ve->base\.instance_divisor\);') {
    $patE8 = 'glVertexAttribBinding\(i, ve->base\.vertex_buffer_index\);\r?\n([ \t]*)glVertexBindingDivisor\(i, ve->base\.instance_divisor\);'
    $mE8 = [regex]::Matches($vr, $patE8)
    if ($mE8.Count -ne 1) { throw "Patch (e8) anchor in vrend_renderer.c expected 1 match, got $($mE8.Count)" }
    $vr = [regex]::Replace($vr, $patE8, "glVertexAttribBinding(i, ve->base.vertex_buffer_index);`n`${1}glVertexBindingDivisor(ve->base.vertex_buffer_index, ve->base.instance_divisor);")
    $vrChanged = $true
}
if (($vr -notmatch 'glVertexBindingDivisor\(ve->base\.vertex_buffer_index, ve->base\.instance_divisor\);') -or
    ($vr -match 'glVertexBindingDivisor\(i, ve->base\.instance_divisor\);')) {
    throw "Patch (e8) verification failed in vrend_renderer.c"
}

if ($vrChanged) {
    Set-Content -Path $vrendRendererPath -Value $vr -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_renderer.c (e1a/e1c, e2, e4, e5, e6, e7, e8)" -ForegroundColor Cyan
}

#    (e1b) Add dual_src_blend bit to struct vrend_shader_key::fs (src/vrend/vrend_shader.h)
$vrendShaderHPath = Join-Path $virglSrc 'src\vrend\vrend_shader.h'
$sh = Get-Content -Raw $vrendShaderHPath
if ($sh -notmatch 'uint32_t dual_src_blend : 1;') {
    $patE1b = '(uint32_t logicop_enabled : 1;)'
    $mE1b = [regex]::Matches($sh, $patE1b)
    if ($mE1b.Count -ne 1) { throw "Patch (e1b) anchor in vrend_shader.h expected 1 match, got $($mE1b.Count)" }
    $sh = [regex]::Replace($sh, $patE1b, "`$1`n         uint32_t dual_src_blend : 1;")
    Set-Content -Path $vrendShaderHPath -Value $sh -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_shader.h (e1b: dual_src_blend shader key)" -ForegroundColor Cyan
}
if ($sh -notmatch 'uint32_t dual_src_blend : 1;') {
    throw "Patch (e1b) verification failed in vrend_shader.h"
}

#    (e1d, e1e) Key EXT_blend_func_extended & GLES dual-src layout(location=0, index=0/1) (src/vrend/vrend_shader.c)
$vrendShaderCPath = Join-Path $virglSrc 'src\vrend\vrend_shader.c'
$sc = Get-Content -Raw $vrendShaderCPath
$scChanged = $false
if ($sc -notmatch 'ctx->cfg->has_dual_src_blend &&') {
    $patE1d = 'if \(ctx->cfg->has_dual_src_blend\)\r?\n\s*emit_ext\(glsl_strbufs, "EXT_blend_func_extended", "require"\);'
    $mE1d = [regex]::Matches($sc, $patE1d)
    if ($mE1d.Count -ne 1) { throw "Patch (e1d) anchor in vrend_shader.c expected 1 match, got $($mE1d.Count)" }
    $repE1d = "if (ctx->cfg->has_dual_src_blend &&`n             ctx->key->fs.dual_src_blend &&`n             !ctx->write_all_cbufs &&`n             ctx->num_outputs > 1)`n            emit_ext(glsl_strbufs, `"EXT_blend_func_extended`", `"require`");"
    $sc = [regex]::Replace($sc, $patE1d, $repE1d)
    $scChanged = $true
}
if (($sc -notmatch 'ctx->key->fs\.dual_src_blend &&') -or
    ($sc -notmatch '!ctx->write_all_cbufs &&') -or
    ($sc -match 'if \(ctx->cfg->has_dual_src_blend\)')) {
    throw "Patch (e1d) verification failed in vrend_shader.c"
}

if ($sc -notmatch 'layout\(location = 0, index = %d\)') {
    $patE1e = 'if \(ctx->cfg->use_gles &&\r?\n\s*ctx->outputs\[i\]\.name == TGSI_SEMANTIC_COLOR &&\r?\n\s*!ctx->cfg->has_dual_src_blend\)\r?\n\s*sprintf\(prefix, "layout\(location = %d\)", ctx->outputs\[i\]\.sid\);'
    $mE1e = [regex]::Matches($sc, $patE1e)
    if ($mE1e.Count -ne 1) { throw "Patch (e1e) anchor in vrend_shader.c expected 1 match, got $($mE1e.Count)" }
    $repE1e = "if (ctx->cfg->use_gles &&`n                ctx->outputs[i].name == TGSI_SEMANTIC_COLOR) {`n               if (ctx->cfg->has_dual_src_blend &&`n                   ctx->key->fs.dual_src_blend &&`n                   ctx->num_outputs > 1 &&`n                   ctx->outputs[i].sid <= 1) {`n                  if (ctx->cfg->glsl_version >= 300)`n                     sprintf(prefix, `"layout(location = 0, index = %d)`", ctx->outputs[i].sid);`n               } else {`n                  sprintf(prefix, `"layout(location = %d)`", ctx->outputs[i].sid);`n               }`n            }"
    $sc = [regex]::Replace($sc, $patE1e, $repE1e)
    $scChanged = $true
}
if (($sc -notmatch 'layout\(location = 0, index = %d\)') -or
    ($sc -match '!ctx->cfg->has_dual_src_blend')) {
    throw "Patch (e1e) verification failed in vrend_shader.c"
}
if ($scChanged) {
    Set-Content -Path $vrendShaderCPath -Value $sc -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_shader.c (e1d/e1e: keyed GLES dual_src_blend)" -ForegroundColor Cyan
}

#    (e3) Guard & unbind current EGLContext on teardown + cache eglDestroySyncKHR via eglGetProcAddress (src/vrend/vrend_winsys_egl.c)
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

if ($ew -notmatch 'PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;') {
    $patE3c1 = '(PFNEGLQUERYDEVICEATTRIBEXTPROC eglQueryDeviceAttrib;)'
    $mE3c1 = [regex]::Matches($ew, $patE3c1)
    if ($mE3c1.Count -ne 1) { throw "Patch (e3c-1) struct egl_funcs anchor expected 1 match, got $($mE3c1.Count)" }
    $ew = [regex]::Replace($ew, $patE3c1, "`$1`n   PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;")
    $ewChanged = $true
}
if ($ew -notmatch 'eglGetProcAddress\("eglDestroySyncKHR"\)') {
    $patE3c2 = '(if \(virgl_egl_supports_fences\(egl\)\) \{)'
    $mE3c2 = [regex]::Matches($ew, $patE3c2)
    if ($mE3c2.Count -ne 1) { throw "Patch (e3c-2) virgl_egl_supports_fences anchor expected 1 match, got $($mE3c2.Count)" }
    $repE3c2 = "`$1`n      egl->funcs.eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress(`"eglDestroySyncKHR`");`n      if (!egl->funcs.eglDestroySyncKHR)`n         egl->funcs.eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress(`"eglDestroySync`");"
    $ew = [regex]::Replace($ew, $patE3c2, $repE3c2)
    $ewChanged = $true
}
if ($ew -notmatch 'egl->funcs\.eglDestroySyncKHR\(egl->egl_display, egl->signaled_fence\);') {
    $patE3c3 = '(?<!\.)eglDestroySyncKHR\(egl->egl_display, egl->signaled_fence\);'
    $mE3c3 = [regex]::Matches($ew, $patE3c3)
    if ($mE3c3.Count -ne 1) { throw "Patch (e3c-3) virgl_egl_destroy sync anchor expected 1 match, got $($mE3c3.Count)" }
    $repE3c3 = "if (egl->funcs.eglDestroySyncKHR)`n         egl->funcs.eglDestroySyncKHR(egl->egl_display, egl->signaled_fence);`n      egl->signaled_fence = EGL_NO_SYNC_KHR;"
    $ew = [regex]::Replace($ew, $patE3c3, $repE3c3)
    $ewChanged = $true
}
if ($ew -notmatch 'egl->funcs\.eglDestroySyncKHR\(egl->egl_display, fence\);') {
    $patE3c4 = '(?<!\.)eglDestroySyncKHR\(egl->egl_display, fence\);'
    $mE3c4 = [regex]::Matches($ew, $patE3c4)
    if ($mE3c4.Count -ne 1) { throw "Patch (e3c-4) virgl_egl_fence_destroy sync anchor expected 1 match, got $($mE3c4.Count)" }
    $repE3c4 = "if (egl && fence != EGL_NO_SYNC_KHR && egl->funcs.eglDestroySyncKHR)`n      egl->funcs.eglDestroySyncKHR(egl->egl_display, fence);"
    $ew = [regex]::Replace($ew, $patE3c4, $repE3c4)
    $ewChanged = $true
}
if (($ew -notmatch 'PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;') -or
    ($ew -notmatch 'eglGetProcAddress\("eglDestroySyncKHR"\)') -or
    ($ew -notmatch 'eglGetProcAddress\("eglDestroySync"\)') -or
    ($ew -notmatch 'egl->funcs\.eglDestroySyncKHR\(egl->egl_display, egl->signaled_fence\);') -or
    ($ew -notmatch 'egl->signaled_fence = EGL_NO_SYNC_KHR;') -or
    ($ew -notmatch 'if \(egl && fence != EGL_NO_SYNC_KHR && egl->funcs\.eglDestroySyncKHR\)') -or
    ($ew -notmatch 'egl->funcs\.eglDestroySyncKHR\(egl->egl_display, fence\);') -or
    ($ew -match '(?<!\.)eglDestroySyncKHR\(')) {
    throw "Patch (e3c) verification failed in vrend_winsys_egl.c"
}

#    (e9) Prefer EGL_OPENGL_ES3_BIT (0x40) in eglChooseConfig with EGL_OPENGL_ES2_BIT fallback (Mali/Xclipse)
if ($ew -notmatch 'conf_att\[3\] = EGL_OPENGL_ES3_BIT;') {
    $patE9 = 'success = eglChooseConfig\(egl->egl_display, conf_att, &egl->egl_conf,\r?\n\s*1, &num_configs\);\r?\n\s*if \(!success \|\| num_configs != 1\)\r?\n\s*goto fail;'
    $mE9 = [regex]::Matches($ew, $patE9)
    if ($mE9.Count -ne 1) { throw "Patch (e9) eglChooseConfig anchor expected 1 match, got $($mE9.Count)" }
    $repE9 = "if (gles) {`n      conf_att[3] = EGL_OPENGL_ES3_BIT;`n      num_configs = 0;`n      success = eglChooseConfig(egl->egl_display, conf_att, &egl->egl_conf,`n                                1, &num_configs);`n      if (!success || num_configs == 0) {`n         conf_att[3] = EGL_OPENGL_ES2_BIT;`n         num_configs = 0;`n         success = eglChooseConfig(egl->egl_display, conf_att, &egl->egl_conf,`n                                   1, &num_configs);`n      }`n   } else {`n      num_configs = 0;`n      success = eglChooseConfig(egl->egl_display, conf_att, &egl->egl_conf,`n                                1, &num_configs);`n   }`n   if (!success || num_configs != 1)`n      goto fail;"
    $ew = [regex]::Replace($ew, $patE9, $repE9)
    $ewChanged = $true
}
if (($ew -notmatch 'conf_att\[3\] = EGL_OPENGL_ES3_BIT;') -or
    ($ew -notmatch 'if \(!success \|\| num_configs == 0\)')) {
    throw "Patch (e9) verification failed in vrend_winsys_egl.c"
}

#    (e10) Resolve eglCreateSyncKHR via eglGetProcAddress & make EGL_SYNC_NATIVE_FENCE_ANDROID non-fatal (Mali/Xclipse)
if ($ew -notmatch 'PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;') {
    $patE10a = '(PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;)'
    $mE10a = [regex]::Matches($ew, $patE10a)
    if ($mE10a.Count -ne 1) { throw "Patch (e10a) struct egl_funcs anchor expected 1 match, got $($mE10a.Count)" }
    $ew = [regex]::Replace($ew, $patE10a, "`$1`n   PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;")
    $ewChanged = $true
}
if ($ew -notmatch 'egl->extension_bits &= ~EGL_KHR_FENCE_SYNC_ANDROID;') {
    $patE10b = 'egl->signaled_fence = eglCreateSyncKHR\(egl->egl_display,\r?\n\s*EGL_SYNC_NATIVE_FENCE_ANDROID, NULL\);\r?\n\s*if \(!egl->signaled_fence\) \{\r?\n\s*virgl_error\("Failed to create signaled fence\\n"\);\r?\n\s*goto fail;\r?\n\s*\}\r?\n\r?\n\s*/\* flush to ensure a native fence object is created prior to exporting\. \*/\r?\n\s*glFlush\(\);'
    $mE10b = [regex]::Matches($ew, $patE10b)
    if ($mE10b.Count -ne 1) { throw "Patch (e10b) signaled_fence anchor expected 1 match, got $($mE10b.Count)" }
    $repE10b = "egl->funcs.eglCreateSyncKHR = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress(`"eglCreateSyncKHR`");`n      egl->signaled_fence = (egl->funcs.eglCreateSyncKHR && egl->funcs.eglDestroySyncKHR)`n         ? egl->funcs.eglCreateSyncKHR(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL)`n         : EGL_NO_SYNC_KHR;`n      if (egl->signaled_fence == EGL_NO_SYNC_KHR) {`n         virgl_warn(`"Failed to create EGL_SYNC_NATIVE_FENCE_ANDROID; disabling native fence sync\n`");`n         egl->extension_bits &= ~EGL_KHR_FENCE_SYNC_ANDROID;`n      } else {`n         /* flush to ensure a native fence object is created prior to exporting. */`n         glFlush();`n      }"
    $ew = [regex]::Replace($ew, $patE10b, $repE10b)
    $ewChanged = $true
}
if ($ew -notmatch 'return egl->funcs\.eglCreateSyncKHR\(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL\);') {
    $patE10c = 'if \(!egl \|\| !has_bit\(egl->extension_bits, EGL_KHR_FENCE_SYNC_ANDROID\)\) \{\r?\n\s*return EGL_NO_SYNC_KHR;\r?\n\s*\}\r?\n\r?\n\s*return eglCreateSyncKHR\(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL\);'
    $mE10c = [regex]::Matches($ew, $patE10c)
    if ($mE10c.Count -ne 1) { throw "Patch (e10c) virgl_egl_fence_create anchor expected 1 match, got $($mE10c.Count)" }
    $repE10c = "if (!egl || !has_bit(egl->extension_bits, EGL_KHR_FENCE_SYNC_ANDROID) || !egl->funcs.eglCreateSyncKHR) {`n      return EGL_NO_SYNC_KHR;`n   }`n`n   return egl->funcs.eglCreateSyncKHR(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);"
    $ew = [regex]::Replace($ew, $patE10c, $repE10c)
    $ewChanged = $true
}
if (($ew -notmatch 'PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;') -or
    ($ew -notmatch 'eglGetProcAddress\("eglCreateSyncKHR"\)') -or
    ($ew -notmatch 'egl->extension_bits &= ~EGL_KHR_FENCE_SYNC_ANDROID;') -or
    ($ew -notmatch 'return egl->funcs\.eglCreateSyncKHR\(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL\);') -or
    ($ew -match 'Failed to create signaled fence') -or
    ($ew -match '(?<!\.)eglCreateSyncKHR\(')) {
    throw "Patch (e10) verification failed in vrend_winsys_egl.c"
}
if ($ewChanged) {
    Set-Content -Path $eglWinsysPath -Value $ew -NoNewline
    Write-Host ">>> Patched virglrenderer/src/vrend/vrend_winsys_egl.c (e3a/e3b/e3c, e9 ES3 config, e10 non-fatal native fence)" -ForegroundColor Cyan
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
