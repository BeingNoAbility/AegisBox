#!/usr/bin/env bash
# Cross-compile upstream libepoxy + virglrenderer (VirGL EGL/GLES + Venus Vulkan) for Android NDK r28+
# as standalone 16KB-aligned PIE executables (jniLibs/<abi>/libaegis_virgl.so) for arm64-v8a & x86_64.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
THIRD_PARTY_DIR="${AEGIS_THIRDPARTY_DIR:-${RUNNER_TEMP:-/tmp}/aegis-thirdparty}"
CLEAN=0
if [[ "${1:-}" == "--clean" ]]; then
  CLEAN=1
fi

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must be set to Android NDK r28+}"
HOST_TAG="linux-x86_64"
if [[ "$(uname -s)" == "Darwin" ]]; then
  HOST_TAG="darwin-x86_64"
fi
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
READELF="$NDK_BIN/llvm-readelf"

mkdir -p "$THIRD_PARTY_DIR"
PKG_CFG_WRAPPER="$THIRD_PARTY_DIR/cross_pkg_config.sh"
cat > "$PKG_CFG_WRAPPER" <<EOF
#!/usr/bin/env bash
exec python3 "$ROOT/scripts/cross_pkg_config.py" "\$@"
EOF
chmod +x "$PKG_CFG_WRAPPER"

EPOXY_COMMIT="d1f952c4565c389d82fd1657153e84e050f35b27"
VIRGL_COMMIT="0ac77b273e0ae134a215a870962a7685865c49c3"
EPOXY_SRC="$THIRD_PARTY_DIR/libepoxy"
VIRGL_SRC="$THIRD_PARTY_DIR/virglrenderer"

if [[ ! -d "$EPOXY_SRC/.git" ]]; then
  git clone https://github.com/anholt/libepoxy.git "$EPOXY_SRC"
fi
git -C "$EPOXY_SRC" checkout --force "$EPOXY_COMMIT"

if [[ ! -d "$VIRGL_SRC/.git" ]]; then
  git clone https://gitlab.freedesktop.org/virgl/virglrenderer.git "$VIRGL_SRC"
fi
git -C "$VIRGL_SRC" checkout --force "$VIRGL_COMMIT"

# Apply minimal idempotent Android NDK patches matching scripts/build_virgl.ps1
python3 - "$VIRGL_SRC" <<'PYEOF'
import os, re, sys

virgl_src = sys.argv[1]

# (a) meson.build: allow Android surfaceless EGL without libgbm
p = os.path.join(virgl_src, "meson.build")
txt = open(p, "r", encoding="utf-8").read()
txt = re.sub(
    r"if with_host_windows or with_host_darwin(\r?\n)",
    r"if with_host_windows or with_host_darwin or with_host_android\1",
    txt,
)
open(p, "w", encoding="utf-8").write(txt)

# (b) vtest/vtest_server.c: PR_SET_DUMPABLE=0, post-fork PR_SET_PDEATHSIG, transient accept, 0666/listen(16)
p = os.path.join(virgl_src, "vtest", "vtest_server.c")
txt = open(p, "r", encoding="utf-8").read()
if "PR_SET_DUMPABLE" not in txt:
    txt = txt.replace(
        "#include <string.h>",
        "#include <string.h>\n#include <errno.h>\n#include <sys/stat.h>\n#ifdef __ANDROID__\n#include <sys/prctl.h>\n#endif",
        1,
    )
    txt = txt.replace(
        "vtest_server_getenv();",
        "#ifdef __ANDROID__\n   prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);\n#endif\n   vtest_server_getenv();",
        1,
    )
    txt = txt.replace(
        "if (listen(server.socket, 1) < 0){",
        "chmod(un.sun_path, 0666);\n   if (listen(server.socket, 16) < 0){",
        1,
    )
    txt = re.sub(
        r'int new_fd = accept\(server\.socket, NULL, NULL\);\r?\n\s*if \(new_fd < 0\) \{\r?\n\s*perror\("Failed to accept socket\."\);\r?\n\s*exit\(1\);\r?\n\s*\}',
        'int new_fd = accept(server.socket, NULL, NULL);\n      if (new_fd < 0) {\n         if (errno == EINTR || errno == EAGAIN || errno == ECONNABORTED)\n            return;\n         perror("Failed to accept socket.");\n         exit(1);\n      }',
        txt,
    )
    txt = re.sub(
        r"static pid_t vtest_server_fork\(void\)\r?\n\{\r?\n\s*pid_t pid = fork\(\);\r?\n\r?\n\s*if \(pid == 0\) \{",
        "static pid_t vtest_server_fork(void)\n{\n   pid_t orig_ppid = getpid();\n   pid_t pid = fork();\n\n   if (pid == 0) {\n#ifdef __ANDROID__\n      prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);\n      prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);\n      if (getppid() != orig_ppid) _exit(1);\n#endif",
        txt,
    )
    open(p, "w", encoding="utf-8").write(txt)

# (c) src/vrend/vrend_winsys.c: non-GBM Android EGL
p = os.path.join(virgl_src, "src", "vrend", "vrend_winsys.c")
txt = open(p, "r", encoding="utf-8").read()
if not re.search(r"defined\(HAVE_EPOXY_EGL_H\)\s*\r?\n\s*\(void\)preferred_fd", txt):
    txt = re.sub(
        r"(#ifdef ENABLE_GBM.*?use_context = CONTEXT_EGL;\r?\n)#else\r?\n(\s*\(void\)preferred_fd;)",
        r"\1#elif defined(HAVE_EPOXY_EGL_H)\n      (void)preferred_fd;\n      egl = virgl_egl_init(EGL_DEFAULT_DISPLAY, flags & VIRGL_RENDERER_USE_SURFACELESS,\n                           flags & VIRGL_RENDERER_USE_GLES);\n      if (!egl)\n         return -1;\n      use_context = CONTEXT_EGL;\n#else\n\2",
        txt,
        flags=re.S,
    )
    txt = re.sub(
        r"void vrend_winsys_cleanup\(void\)\r?\n\{\r?\n#ifdef ENABLE_GBM\r?\n(.*?)if \(gbm\) \{\r?\n\s*virgl_gbm_fini\(gbm\);\r?\n\s*gbm = NULL;\r?\n\s*\}",
        r"void vrend_winsys_cleanup(void)\n{\n#ifdef HAVE_EPOXY_EGL_H\n\1#ifdef ENABLE_GBM\n      if (gbm) {\n         virgl_gbm_fini(gbm);\n         gbm = NULL;\n      }\n#endif",
        txt,
        flags=re.S,
    )
    open(p, "w", encoding="utf-8").write(txt)

# (d) src/vrend/vrend_winsys_egl.c: universal Android EGL (1x1 Pbuffer + GLES3 fallback)
p = os.path.join(virgl_src, "src", "vrend", "vrend_winsys_egl.c")
txt = open(p, "r", encoding="utf-8").read()
if "dummy_surface" not in txt:
    txt = re.sub(
        r"(EGLConfig egl_conf;\r?\n\s*EGLContext egl_ctx;)",
        r"\1\n   EGLSurface dummy_surface;",
        txt,
    )
    txt = re.sub(
        r"(static bool virgl_egl_check_extensions\(struct virgl_egl \*egl\)\r?\n\{)",
        r"\1\n#ifdef __ANDROID__\n   (void)egl;\n   return true;\n#endif",
        txt,
    )
    txt = re.sub(
        r"egl->egl_ctx = eglCreateContext\(egl->egl_display, egl->egl_conf, EGL_NO_CONTEXT,\r?\n\s*ctx_att\);",
        "static const EGLint ctx_att_gles3[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };\n   egl->egl_ctx = gles ? eglCreateContext(egl->egl_display, egl->egl_conf, EGL_NO_CONTEXT, ctx_att_gles3) : EGL_NO_CONTEXT;\n   if (!egl->egl_ctx)\n      egl->egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, EGL_NO_CONTEXT, ctx_att);",
        txt,
    )
    txt = re.sub(
        r"eglMakeCurrent\(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE,\r?\n\s*egl->egl_ctx\);",
        lambda _m: (
            'egl->dummy_surface = EGL_NO_SURFACE;\n'
            '   if (!eglMakeCurrent(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, egl->egl_ctx)) {\n'
            '      static const EGLint pbuf_att[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };\n'
            '      egl->dummy_surface = eglCreatePbufferSurface(egl->egl_display, egl->egl_conf, pbuf_att);\n'
            '      if (egl->dummy_surface == EGL_NO_SURFACE ||\n'
            '          !eglMakeCurrent(egl->egl_display, egl->dummy_surface, egl->dummy_surface, egl->egl_ctx)) {\n'
            '         virgl_error("Failed to make Android EGL context current (surfaceless & 1x1 pbuffer)\\n");\n'
            '         goto fail;\n'
            '      }\n'
            '   }'
        ),
        txt,
    )
    txt = txt.replace(
        "eglDestroyContext(egl->egl_display, egl->egl_ctx);",
        "if (egl->dummy_surface != EGL_NO_SURFACE) eglDestroySurface(egl->egl_display, egl->dummy_surface);\n   eglDestroyContext(egl->egl_display, egl->egl_ctx);",
    )
    txt = re.sub(
        r"egl_ctx = eglCreateContext\(egl->egl_display,\r?\n\s*egl->egl_conf,\r?\n\s*vparams->shared \? eglGetCurrentContext\(\) : EGL_NO_CONTEXT,\r?\n\s*ctx_att\);\r?\n\s*return \(virgl_renderer_gl_context\)egl_ctx;",
        "EGLContext share_ctx = vparams->shared ? eglGetCurrentContext() : EGL_NO_CONTEXT;\n   egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, share_ctx, ctx_att);\n   if (egl_ctx == EGL_NO_CONTEXT) {\n      EGLint fallback_att[] = { EGL_CONTEXT_CLIENT_VERSION, vparams->major_ver >= 3 ? 3 : 2, EGL_NONE };\n      egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, share_ctx, fallback_att);\n      if (egl_ctx == EGL_NO_CONTEXT && fallback_att[1] > 2) {\n         fallback_att[1] = 2;\n         egl_ctx = eglCreateContext(egl->egl_display, egl->egl_conf, share_ctx, fallback_att);\n      }\n   }\n   return (virgl_renderer_gl_context)egl_ctx;",
        txt,
    )
    txt = re.sub(
        r"return eglMakeCurrent\(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE,\r?\n\s*egl_ctx\) \? 0 : -1;",
        "EGLSurface surf = (egl_ctx == EGL_NO_CONTEXT) ? EGL_NO_SURFACE : egl->dummy_surface;\n   return eglMakeCurrent(egl->egl_display, surf, surf, egl_ctx) ? 0 : -1;",
        txt,
    )
    open(p, "w", encoding="utf-8").write(txt)

# (e1a, e1c, e2, e4, e5, e6, e7, e8) src/vrend/vrend_renderer.c
p = os.path.join(virgl_src, "src", "vrend", "vrend_renderer.c")
txt = open(p, "r", encoding="utf-8").read()
changed = False
if "GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT" not in txt:
    txt, n = re.subn(
        r"(if \(!vrend_winsys_has_gl_colorspace\(\)\)\r?\n\s*clear_feature\(feat_srgb_write_control\)\s*;)",
        (
            r"\1"
            "\n#ifdef __ANDROID__"
            "\n   if (vrend_state.use_gles && has_feature(feat_dual_src_blend)) {"
            "\n      GLint max_dual_src = 0;"
            "\n#ifdef GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT"
            "\n      glGetIntegerv(GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT, &max_dual_src);"
            "\n#else"
            "\n      glGetIntegerv(0x88FC, &max_dual_src);"
            "\n#endif"
            "\n      if (max_dual_src < 1)"
            "\n         clear_feature(feat_dual_src_blend);"
            "\n   }"
            "\n#endif"
        ),
        txt,
    )
    assert n == 1, f"Patch (e1a) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    "GL_MAX_DUAL_SOURCE_DRAW_BUFFERS_EXT" in txt
    and "if (max_dual_src < 1)" in txt
    and "clear_feature(feat_dual_src_blend);" in txt
), "Patch (e1a) verification failed in vrend_renderer.c"

if "key->fs.dual_src_blend = util_blend_state_is_dual(&sub_ctx->blend_state, 0);" not in txt:
    txt, n = re.subn(
        r"(if \(vrend_state\.use_gles && can_emulate_logicop\(sub_ctx->blend_state\.logicop_func\)\) \{\r?\n\s*key->fs\.logicop_enabled = sub_ctx->blend_state\.logicop_enable;\r?\n\s*key->fs\.logicop_func = sub_ctx->blend_state\.logicop_func;\r?\n\s*\})",
        r"\1\n      if (vrend_state.use_gles && has_feature(feat_dual_src_blend))\n         key->fs.dual_src_blend = util_blend_state_is_dual(&sub_ctx->blend_state, 0);",
        txt,
    )
    assert n == 1, f"Patch (e1c) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    "key->fs.dual_src_blend = util_blend_state_is_dual(&sub_ctx->blend_state, 0);" in txt
), "Patch (e1c) verification failed in vrend_renderer.c"

if "blit_info.has_srgb_write_control = has_feature(feat_srgb_write_control);" not in txt:
    txt, n = re.subn(
        r"blit_info\.has_srgb_write_control = has_feature\(feat_texture_srgb_decode\);\r?\n\s*blit_info\.has_texture_srgb_decode = has_feature\(feat_srgb_write_control\);",
        "blit_info.has_srgb_write_control = has_feature(feat_srgb_write_control);\n      blit_info.has_texture_srgb_decode = has_feature(feat_texture_srgb_decode);",
        txt,
    )
    assert n == 1, f"Patch (e2) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    "blit_info.has_srgb_write_control = has_feature(feat_srgb_write_control);" in txt
    and "blit_info.has_texture_srgb_decode = has_feature(feat_texture_srgb_decode);" in txt
    and "blit_info.has_srgb_write_control = has_feature(feat_texture_srgb_decode);" not in txt
), "Patch (e2) verification failed in vrend_renderer.c"

if not re.search(r'if \(getenv\("VIRGL_USE_INTEGER"\)\)\r?\n\s*return true;\r?\n#ifdef __ANDROID__', txt):
    txt, n = re.subn(
        r'(static bool use_integer\(void\) \{\r?\n\s*if \(getenv\("VIRGL_USE_INTEGER"\)\)\r?\n\s*return true;)',
        r"\1\n#ifdef __ANDROID__\n   if (vrend_state.use_gles)\n      return true;\n#endif",
        txt,
    )
    assert n == 1, f"Patch (e4) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert re.search(
    r'if \(getenv\("VIRGL_USE_INTEGER"\)\)\r?\n\s*return true;\r?\n#ifdef __ANDROID__\r?\n\s*if \(vrend_state\.use_gles\)\r?\n\s*return true;\r?\n#endif',
    txt,
), "Patch (e4) verification failed in vrend_renderer.c"

if "return tex_conv_table[format].glformat == GL_RED;" not in txt:
    txt, n = re.subn(
        r"bool vrend_format_is_emulated_alpha\(enum virgl_formats format\)\r?\n\{\r?\n\s*if \(vrend_state\.use_gles \|\| !vrend_state\.use_core_profile\)\r?\n\s*return false;\r?\n\s*return \(format == VIRGL_FORMAT_A8_UNORM \|\|\r?\n\s*format == VIRGL_FORMAT_A16_UNORM\);\r?\n\}",
        (
            "bool vrend_format_is_emulated_alpha(enum virgl_formats format)\n"
            "{\n"
            "   if (format == VIRGL_FORMAT_A8_UNORM ||\n"
            "       format == VIRGL_FORMAT_A16_UNORM)\n"
            "      return tex_conv_table[format].glformat == GL_RED;\n"
            "   return false;\n"
            "}"
        ),
        txt,
    )
    assert n == 1, f"Patch (e5) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    "return tex_conv_table[format].glformat == GL_RED;" in txt
    and "if (vrend_state.use_gles || !vrend_state.use_core_profile)" not in txt
), "Patch (e5) verification failed in vrend_renderer.c"

if "blit_info.src_view == src_res->gl_id && src_res->base.target != PIPE_BUFFER" not in txt:
    txt, n = re.subn(
        r"(vrend_renderer_blit_gl\(ctx, src_res, dst_res, &blit_info\);)",
        (
            r"\1"
            "\n      if (blit_info.src_view == src_res->gl_id && src_res->base.target != PIPE_BUFFER) {"
            "\n         struct vrend_texture *src_tex = (struct vrend_texture *)src_res;"
            "\n         src_tex->cur_swizzle[0] = src_tex->cur_swizzle[1] ="
            "\n            src_tex->cur_swizzle[2] = src_tex->cur_swizzle[3] = -1;"
            "\n         src_tex->cur_base = (GLuint)-1;"
            "\n         src_tex->cur_max = 10000;"
            "\n         src_tex->cur_srgb_decode = 0;"
            "\n      }"
        ),
        txt,
    )
    assert n == 1, f"Patch (e6) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    "blit_info.src_view == src_res->gl_id && src_res->base.target != PIPE_BUFFER" in txt
    and "src_tex->cur_srgb_decode = 0;" in txt
), "Patch (e6) verification failed in vrend_renderer.c"

if 'FEAT(arb_or_gles_ext_texture_buffer, 31, 32, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", "GL_OES_texture_buffer"),' not in txt:
    txt, n = re.subn(
        r'FEAT\(arb_or_gles_ext_texture_buffer, 31, UNAVAIL, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", NULL\),',
        'FEAT(arb_or_gles_ext_texture_buffer, 31, 32, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", "GL_OES_texture_buffer"),',
        txt,
    )
    assert n == 1, f"Patch (e7) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    'FEAT(arb_or_gles_ext_texture_buffer, 31, 32, "GL_ARB_texture_buffer_object", "GL_EXT_texture_buffer", "GL_OES_texture_buffer"),' in txt
    and "FEAT(arb_or_gles_ext_texture_buffer, 31, UNAVAIL," not in txt
), "Patch (e7) verification failed in vrend_renderer.c"

if "glVertexBindingDivisor(ve->base.vertex_buffer_index, ve->base.instance_divisor);" not in txt:
    txt, n = re.subn(
        r"glVertexAttribBinding\(i, ve->base\.vertex_buffer_index\);\r?\n([ \t]*)glVertexBindingDivisor\(i, ve->base\.instance_divisor\);",
        r"glVertexAttribBinding(i, ve->base.vertex_buffer_index);\n\1glVertexBindingDivisor(ve->base.vertex_buffer_index, ve->base.instance_divisor);",
        txt,
    )
    assert n == 1, f"Patch (e8) anchor in vrend_renderer.c expected 1 match, got {n}"
    changed = True
assert (
    "glVertexBindingDivisor(ve->base.vertex_buffer_index, ve->base.instance_divisor);" in txt
    and "glVertexBindingDivisor(i, ve->base.instance_divisor);" not in txt
), "Patch (e8) verification failed in vrend_renderer.c"

if changed:
    open(p, "w", encoding="utf-8").write(txt)

# (e1b) Add dual_src_blend bit to struct vrend_shader_key::fs in src/vrend/vrend_shader.h
p = os.path.join(virgl_src, "src", "vrend", "vrend_shader.h")
txt = open(p, "r", encoding="utf-8").read()
if "uint32_t dual_src_blend : 1;" not in txt:
    txt, n = re.subn(
        r"(uint32_t logicop_enabled : 1;)",
        r"\1\n         uint32_t dual_src_blend : 1;",
        txt,
    )
    assert n == 1, f"Patch (e1b) anchor in vrend_shader.h expected 1 match, got {n}"
    open(p, "w", encoding="utf-8").write(txt)
assert "uint32_t dual_src_blend : 1;" in txt, "Patch (e1b) verification failed in vrend_shader.h"

# (e1d, e1e) Key EXT_blend_func_extended & GLES dual-src layout(location=0, index=0/1) in src/vrend/vrend_shader.c
p = os.path.join(virgl_src, "src", "vrend", "vrend_shader.c")
txt = open(p, "r", encoding="utf-8").read()
changed = False
if "ctx->cfg->has_dual_src_blend &&" not in txt:
    txt, n = re.subn(
        r'if \(ctx->cfg->has_dual_src_blend\)\r?\n\s*emit_ext\(glsl_strbufs, "EXT_blend_func_extended", "require"\);',
        (
            "if (ctx->cfg->has_dual_src_blend &&\n"
            "             ctx->key->fs.dual_src_blend &&\n"
            "             !ctx->write_all_cbufs &&\n"
            "             ctx->num_outputs > 1)\n"
            '            emit_ext(glsl_strbufs, "EXT_blend_func_extended", "require");'
        ),
        txt,
    )
    assert n == 1, f"Patch (e1d) anchor in vrend_shader.c expected 1 match, got {n}"
    changed = True
assert (
    "ctx->key->fs.dual_src_blend &&" in txt
    and "!ctx->write_all_cbufs &&" in txt
    and "if (ctx->cfg->has_dual_src_blend)" not in txt
), "Patch (e1d) verification failed in vrend_shader.c"

if "layout(location = 0, index = %d)" not in txt:
    txt, n = re.subn(
        r'if \(ctx->cfg->use_gles &&\r?\n\s*ctx->outputs\[i\]\.name == TGSI_SEMANTIC_COLOR &&\r?\n\s*!ctx->cfg->has_dual_src_blend\)\r?\n\s*sprintf\(prefix, "layout\(location = %d\)", ctx->outputs\[i\]\.sid\);',
        (
            "if (ctx->cfg->use_gles &&\n"
            "                ctx->outputs[i].name == TGSI_SEMANTIC_COLOR) {\n"
            "               if (ctx->cfg->has_dual_src_blend &&\n"
            "                   ctx->key->fs.dual_src_blend &&\n"
            "                   ctx->num_outputs > 1 &&\n"
            "                   ctx->outputs[i].sid <= 1) {\n"
            "                  if (ctx->cfg->glsl_version >= 300)\n"
            '                     sprintf(prefix, "layout(location = 0, index = %d)", ctx->outputs[i].sid);\n'
            "               } else {\n"
            '                  sprintf(prefix, "layout(location = %d)", ctx->outputs[i].sid);\n'
            "               }\n"
            "            }"
        ),
        txt,
    )
    assert n == 1, f"Patch (e1e) anchor in vrend_shader.c expected 1 match, got {n}"
    changed = True
assert (
    "layout(location = 0, index = %d)" in txt
    and "!ctx->cfg->has_dual_src_blend" not in txt
), "Patch (e1e) verification failed in vrend_shader.c"
if changed:
    open(p, "w", encoding="utf-8").write(txt)

# (e3) Guard & unbind current EGLContext on teardown + cache eglDestroySyncKHR via eglGetProcAddress in src/vrend/vrend_winsys_egl.c
p = os.path.join(virgl_src, "src", "vrend", "vrend_winsys_egl.c")
txt = open(p, "r", encoding="utf-8").read()
changed = False
if "if (eglGetCurrentContext() == egl_ctx)" not in txt:
    txt, n = re.subn(
        r"void virgl_egl_destroy_context\(struct virgl_egl \*egl, virgl_renderer_gl_context virglctx\)\r?\n\{\r?\n\s*EGLContext egl_ctx = \(EGLContext\)virglctx;\r?\n\s*eglDestroyContext\(egl->egl_display, egl_ctx\);\r?\n\}",
        (
            "void virgl_egl_destroy_context(struct virgl_egl *egl, virgl_renderer_gl_context virglctx)\n"
            "{\n"
            "   EGLContext egl_ctx = (EGLContext)virglctx;\n"
            "   if (!egl || egl_ctx == EGL_NO_CONTEXT)\n"
            "      return;\n"
            "   if (eglGetCurrentContext() == egl_ctx)\n"
            "      eglMakeCurrent(egl->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);\n"
            "   eglDestroyContext(egl->egl_display, egl_ctx);\n"
            "}"
        ),
        txt,
    )
    assert n == 1, f"Patch (e3a) virgl_egl_destroy_context anchor expected 1 match, got {n}"
    changed = True
assert (
    "if (!egl || egl_ctx == EGL_NO_CONTEXT)" in txt
    and "if (eglGetCurrentContext() == egl_ctx)" in txt
), "Patch (e3a) verification failed in vrend_winsys_egl.c"

if "if (egl->egl_ctx != EGL_NO_CONTEXT) eglDestroyContext(egl->egl_display, egl->egl_ctx);" not in txt:
    txt, n = re.subn(
        r"^([ \t]*)eglDestroyContext\(egl->egl_display, egl->egl_ctx\);",
        r"\1if (egl->egl_ctx != EGL_NO_CONTEXT) eglDestroyContext(egl->egl_display, egl->egl_ctx);",
        txt,
        flags=re.M,
    )
    assert n == 1, f"Patch (e3b) virgl_egl_destroy anchor expected 1 match, got {n}"
    changed = True
assert (
    "if (egl->egl_ctx != EGL_NO_CONTEXT) eglDestroyContext(egl->egl_display, egl->egl_ctx);" in txt
), "Patch (e3b) verification failed in vrend_winsys_egl.c"

if "PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;" not in txt:
    txt, n = re.subn(
        r"(PFNEGLQUERYDEVICEATTRIBEXTPROC eglQueryDeviceAttrib;)",
        r"\1\n   PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;",
        txt,
    )
    assert n == 1, f"Patch (e3c-1) struct egl_funcs anchor expected 1 match, got {n}"
    changed = True

if 'eglGetProcAddress("eglDestroySyncKHR")' not in txt:
    txt, n = re.subn(
        r"(if \(virgl_egl_supports_fences\(egl\)\) \{)",
        (
            r"\1"
            '\n      egl->funcs.eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");'
            "\n      if (!egl->funcs.eglDestroySyncKHR)"
            '\n         egl->funcs.eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySync");'
        ),
        txt,
    )
    assert n == 1, f"Patch (e3c-2) virgl_egl_supports_fences anchor expected 1 match, got {n}"
    changed = True

if "egl->funcs.eglDestroySyncKHR(egl->egl_display, egl->signaled_fence);" not in txt:
    txt, n = re.subn(
        r"(?<!\.)eglDestroySyncKHR\(egl->egl_display, egl->signaled_fence\);",
        (
            "if (egl->funcs.eglDestroySyncKHR)\n"
            "         egl->funcs.eglDestroySyncKHR(egl->egl_display, egl->signaled_fence);\n"
            "      egl->signaled_fence = EGL_NO_SYNC_KHR;"
        ),
        txt,
    )
    assert n == 1, f"Patch (e3c-3) virgl_egl_destroy sync anchor expected 1 match, got {n}"
    changed = True

if "egl->funcs.eglDestroySyncKHR(egl->egl_display, fence);" not in txt:
    txt, n = re.subn(
        r"(?<!\.)eglDestroySyncKHR\(egl->egl_display, fence\);",
        (
            "if (egl && fence != EGL_NO_SYNC_KHR && egl->funcs.eglDestroySyncKHR)\n"
            "      egl->funcs.eglDestroySyncKHR(egl->egl_display, fence);"
        ),
        txt,
    )
    assert n == 1, f"Patch (e3c-4) virgl_egl_fence_destroy sync anchor expected 1 match, got {n}"
    changed = True

assert (
    "PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;" in txt
    and 'eglGetProcAddress("eglDestroySyncKHR")' in txt
    and 'eglGetProcAddress("eglDestroySync")' in txt
    and "egl->funcs.eglDestroySyncKHR(egl->egl_display, egl->signaled_fence);" in txt
    and "egl->signaled_fence = EGL_NO_SYNC_KHR;" in txt
    and "if (egl && fence != EGL_NO_SYNC_KHR && egl->funcs.eglDestroySyncKHR)" in txt
    and "egl->funcs.eglDestroySyncKHR(egl->egl_display, fence);" in txt
    and not re.search(r"(?<!\.)eglDestroySyncKHR\(", txt)
), "Patch (e3c) verification failed in vrend_winsys_egl.c"

# (e9) Prefer EGL_OPENGL_ES3_BIT (0x40) in eglChooseConfig with EGL_OPENGL_ES2_BIT fallback (Mali/Xclipse)
if "conf_att[3] = EGL_OPENGL_ES3_BIT;" not in txt:
    txt, n = re.subn(
        r"success = eglChooseConfig\(egl->egl_display, conf_att, &egl->egl_conf,\r?\n\s*1, &num_configs\);\r?\n\s*if \(!success \|\| num_configs != 1\)\r?\n\s*goto fail;",
        (
            "if (gles) {\n"
            "      conf_att[3] = EGL_OPENGL_ES3_BIT;\n"
            "      num_configs = 0;\n"
            "      success = eglChooseConfig(egl->egl_display, conf_att, &egl->egl_conf,\n"
            "                                1, &num_configs);\n"
            "      if (!success || num_configs == 0) {\n"
            "         conf_att[3] = EGL_OPENGL_ES2_BIT;\n"
            "         num_configs = 0;\n"
            "         success = eglChooseConfig(egl->egl_display, conf_att, &egl->egl_conf,\n"
            "                                   1, &num_configs);\n"
            "      }\n"
            "   } else {\n"
            "      num_configs = 0;\n"
            "      success = eglChooseConfig(egl->egl_display, conf_att, &egl->egl_conf,\n"
            "                                1, &num_configs);\n"
            "   }\n"
            "   if (!success || num_configs != 1)\n"
            "      goto fail;"
        ),
        txt,
    )
    assert n == 1, f"Patch (e9) eglChooseConfig anchor expected 1 match, got {n}"
    changed = True
assert (
    "conf_att[3] = EGL_OPENGL_ES3_BIT;" in txt
    and "if (!success || num_configs == 0)" in txt
), "Patch (e9) verification failed in vrend_winsys_egl.c"

# (e10) Resolve eglCreateSyncKHR via eglGetProcAddress & make EGL_SYNC_NATIVE_FENCE_ANDROID non-fatal (Mali/Xclipse)
if "PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;" not in txt:
    txt, n = re.subn(
        r"(PFNEGLDESTROYSYNCKHRPROC eglDestroySyncKHR;)",
        r"\1\n   PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;",
        txt,
    )
    assert n == 1, f"Patch (e10a) struct egl_funcs anchor expected 1 match, got {n}"
    changed = True

if "egl->extension_bits &= ~EGL_KHR_FENCE_SYNC_ANDROID;" not in txt:
    txt, n = re.subn(
        r'egl->signaled_fence = eglCreateSyncKHR\(egl->egl_display,\r?\n\s*EGL_SYNC_NATIVE_FENCE_ANDROID, NULL\);\r?\n\s*if \(!egl->signaled_fence\) \{\r?\n\s*virgl_error\("Failed to create signaled fence\\n"\);\r?\n\s*goto fail;\r?\n\s*\}\r?\n\r?\n\s*/\* flush to ensure a native fence object is created prior to exporting\. \*/\r?\n\s*glFlush\(\);',
        lambda _m: (
            'egl->funcs.eglCreateSyncKHR = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");\n'
            '      egl->signaled_fence = (egl->funcs.eglCreateSyncKHR && egl->funcs.eglDestroySyncKHR)\n'
            '         ? egl->funcs.eglCreateSyncKHR(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL)\n'
            '         : EGL_NO_SYNC_KHR;\n'
            '      if (egl->signaled_fence == EGL_NO_SYNC_KHR) {\n'
            '         virgl_warn("Failed to create EGL_SYNC_NATIVE_FENCE_ANDROID; disabling native fence sync\\n");\n'
            '         egl->extension_bits &= ~EGL_KHR_FENCE_SYNC_ANDROID;\n'
            '      } else {\n'
            '         /* flush to ensure a native fence object is created prior to exporting. */\n'
            '         glFlush();\n'
            '      }'
        ),
        txt,
    )
    assert n == 1, f"Patch (e10b) signaled_fence anchor expected 1 match, got {n}"
    changed = True

if "return egl->funcs.eglCreateSyncKHR(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);" not in txt:
    txt, n = re.subn(
        r"if \(!egl \|\| !has_bit\(egl->extension_bits, EGL_KHR_FENCE_SYNC_ANDROID\)\) \{\r?\n\s*return EGL_NO_SYNC_KHR;\r?\n\s*\}\r?\n\r?\n\s*return eglCreateSyncKHR\(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL\);",
        (
            "if (!egl || !has_bit(egl->extension_bits, EGL_KHR_FENCE_SYNC_ANDROID) || !egl->funcs.eglCreateSyncKHR) {\n"
            "      return EGL_NO_SYNC_KHR;\n"
            "   }\n\n"
            "   return egl->funcs.eglCreateSyncKHR(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);"
        ),
        txt,
    )
    assert n == 1, f"Patch (e10c) virgl_egl_fence_create anchor expected 1 match, got {n}"
    changed = True

assert (
    "PFNEGLCREATESYNCKHRPROC eglCreateSyncKHR;" in txt
    and 'eglGetProcAddress("eglCreateSyncKHR")' in txt
    and "egl->extension_bits &= ~EGL_KHR_FENCE_SYNC_ANDROID;" in txt
    and "return egl->funcs.eglCreateSyncKHR(egl->egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);" in txt
    and "Failed to create signaled fence" not in txt
    and not re.search(r"(?<!\.)eglCreateSyncKHR\(", txt)
), "Patch (e10) verification failed in vrend_winsys_egl.c"

if changed:
    open(p, "w", encoding="utf-8").write(txt)
print(">>> Applied idempotent Android patches to virglrenderer")
PYEOF

build_abi() {
  local abi="$1" triple="$2" cpu_family="$3" cpu="$4"
  local stage="$THIRD_PARTY_DIR/stage-$abi"
  local epoxy_build="$THIRD_PARTY_DIR/build-epoxy-$abi"
  local virgl_build="$THIRD_PARTY_DIR/build-virgl-$abi"
  if [[ "$CLEAN" -eq 1 ]]; then
    rm -rf "$stage" "$epoxy_build" "$virgl_build"
  fi
  local stage_usr="$stage/usr"
  mkdir -p "$stage_usr/lib/pkgconfig"

  local cross_file="$THIRD_PARTY_DIR/cross-$abi.ini"
  cat > "$cross_file" <<EOF
[binaries]
c = '$NDK_BIN/${triple}-clang'
cpp = '$NDK_BIN/${triple}-clang++'
ar = '$NDK_BIN/llvm-ar'
strip = '$NDK_BIN/llvm-strip'
pkg-config = '$PKG_CFG_WRAPPER'
pkgconfig = '$PKG_CFG_WRAPPER'

[built-in options]
c_args = ['-fPIC', '-O2', '-I$stage_usr/include']
cpp_args = ['-fPIC', '-O2', '-I$stage_usr/include']
c_link_args = ['-L$stage_usr/lib', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']
cpp_link_args = ['-L$stage_usr/lib', '-Wl,-z,max-page-size=16384', '-Wl,-z,common-page-size=16384']

[host_machine]
system = 'android'
cpu_family = '$cpu_family'
cpu = '$cpu'
endian = 'little'
EOF

  export PKG_CONFIG_LIBDIR="$stage_usr/lib/pkgconfig"
  export PKG_CONFIG_PATH="$stage_usr/lib/pkgconfig"

  echo ">>> [$abi] Building static libepoxy (Android EGL/GLES)..."
  if [[ ! -f "$epoxy_build/build.ninja" ]]; then
    meson setup "$epoxy_build" "$EPOXY_SRC" \
      --cross-file "$cross_file" \
      --prefix=/usr \
      --libdir=lib \
      --buildtype=release \
      --default-library=static \
      -Degl=yes -Dglx=no -Dx11=false -Dtests=false -Ddocs=false
  fi
  meson compile -C "$epoxy_build"
  meson install -C "$epoxy_build" --destdir "$stage"

  local epoxy_pc="$stage_usr/lib/pkgconfig/epoxy.pc"
  if [[ -f "$epoxy_pc" ]]; then
    python3 - "$epoxy_pc" "$stage_usr" <<'PYEOF'
import re, sys
pc_path, stage_usr = sys.argv[1], sys.argv[2]
txt = open(pc_path, "r", encoding="utf-8").read()
txt = re.sub(r"^prefix=.*$", f"prefix={stage_usr}", txt, flags=re.M)
if "-lEGL" not in txt:
    txt = re.sub(r"(Libs:.*)", r"\1 -lEGL -lGLESv2 -ldl", txt)
open(pc_path, "w", encoding="utf-8").write(txt)
PYEOF
  fi

  echo ">>> [$abi] Building virglrenderer + virgl_test_server (VirGL + Venus)..."
  if [[ ! -f "$virgl_build/build.ninja" ]]; then
    meson setup "$virgl_build" "$VIRGL_SRC" \
      --cross-file "$cross_file" \
      --prefix=/usr \
      --libdir=lib \
      --buildtype=release \
      --default-library=static \
      -Dplatforms=egl \
      -Dvrend=true \
      -Dvenus=true \
      -Dvulkan-dload=true \
      -Drender-server-mode=thread \
      -Drender-server-worker=thread \
      -Dcheck-gl-errors=false \
      -Dvideo=false \
      -Dtests=false
  fi
  meson compile -C "$virgl_build" vtest/virgl_test_server

  local jni_dst_dir="$ROOT/android/app/src/main/jniLibs/$abi"
  mkdir -p "$jni_dst_dir"
  local jni_dst="$jni_dst_dir/libaegis_virgl.so"
  cp "$virgl_build/vtest/virgl_test_server" "$jni_dst"

  python3 - "$READELF" "$jni_dst" <<'PYEOF'
import re, subprocess, sys
out = subprocess.check_output([sys.argv[1], "-l", sys.argv[2]], text=True)
loads = [l.strip() for l in out.splitlines() if re.match(r"^\s*LOAD\s", l)]
assert loads, f"No LOAD segments in {sys.argv[2]}"
for l in loads:
    cols = l.split()
    align = int(cols[-1], 16)
    assert align >= 16384 and align % 16384 == 0, f"Bad 16KB align {hex(align)} in {sys.argv[2]}"
    assert int(cols[1], 16) % 16384 == int(cols[2], 16) % 16384, f"Bad mod-16KB offset/vaddr in {sys.argv[2]}"
assert any("INTERP" in l for l in out.splitlines()), f"PT_INTERP missing in {sys.argv[2]}"
PYEOF
  echo "  [OK] $abi/libaegis_virgl.so (16KB aligned PIE)"
}

build_abi "arm64-v8a" "aarch64-linux-android33" "aarch64" "armv8-a"
build_abi "x86_64"    "x86_64-linux-android33"  "x86_64"  "x86_64"
echo ">>> Upstream virglrenderer (libaegis_virgl.so) built cleanly for arm64-v8a & x86_64!"
