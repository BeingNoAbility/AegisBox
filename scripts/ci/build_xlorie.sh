#!/usr/bin/env bash
# Cross-compile standalone headless GPLv3 Xlorie (DRI3 + Present + MIT-SHM + XTEST + RandR + GLX)
# for Android NDK r28+ as 16KB-aligned PIE executables (jniLibs/<abi>/libaegis_xlorie.so).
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
TOOLCHAIN="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake"
READELF="$NDK_BIN/llvm-readelf"
STRIP="$NDK_BIN/llvm-strip"

CMAKE_BIN="${CMAKE_BIN:-$(command -v cmake)}"
NINJA_BIN="${NINJA_BIN:-$(command -v ninja)}"

PINNED_COMMIT="f380e280fd6c659005d3116f0cce7ead05751f63"
X11_SRC="$THIRD_PARTY_DIR/termux-x11"
mkdir -p "$THIRD_PARTY_DIR"

if [[ ! -d "$X11_SRC/.git" ]]; then
  git clone --depth 1 https://github.com/termux/termux-x11.git "$X11_SRC"
fi
if ! git -C "$X11_SRC" cat-file -e "${PINNED_COMMIT}^{commit}" 2>/dev/null; then
  git -C "$X11_SRC" fetch --depth 1 origin "$PINNED_COMMIT"
fi
git -C "$X11_SRC" checkout --force "$PINNED_COMMIT"
git -C "$X11_SRC" submodule update --init --depth 1 --jobs 8

CPP_ROOT="$X11_SRC/lorie/src/main/cpp"
AEGIS_CPP_DIR="$ROOT/android/app/src/main/cpp"
AEGIS_MAIN_SRC="$AEGIS_CPP_DIR/aegis_xlorie_main.c"
AEGIS_INPUT_SRC="$AEGIS_CPP_DIR/aegis_xlorie_input.c"

# Apply minimal idempotent patches matching scripts/build_xlorie.ps1
python3 - "$CPP_ROOT" "$AEGIS_CPP_DIR" "$AEGIS_MAIN_SRC" "$AEGIS_INPUT_SRC" <<'PYEOF'
import os, re, sys

cpp_root, aegis_cpp_dir, aegis_main, aegis_input = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]

# (a) lorie/buffer.c: expose LorieBuffer_getFd()
buf_c = os.path.join(cpp_root, "lorie", "buffer.c")
txt = open(buf_c, "r", encoding="utf-8").read()
if "LorieBuffer_getFd" not in txt:
    txt += """
int LorieBuffer_getFd(LorieBuffer* buffer, off_t* outOffset, bool* outImported) {
    if (!buffer) return -1;
    if (outOffset) *outOffset = buffer->offset;
    if (outImported) *outImported = buffer->importedFd;
    return buffer->fd;
}
"""
    open(buf_c, "w", encoding="utf-8").write(txt)

# (b0) lorie/xserver/InitInput.c: fix upstream 0-indexed button map bug in lorieTouchProc
init_in = os.path.join(cpp_root, "lorie", "xserver", "InitInput.c")
txt = open(init_in, "r", encoding="utf-8").read()
if re.search(r"map\[0\]\s*=\s*1;", txt):
    txt = re.sub(r"map\[0\]\s*=\s*1;", "map[1] = 1;", txt, count=1)
    open(init_in, "w", encoding="utf-8").write(txt)

# (b) lorie/xserver/InitOutput.c: initial mode + dpi + vsync/resize/input hooks + ddxReady + upstream mmHeight bugfix
init_out = os.path.join(cpp_root, "lorie", "xserver", "InitOutput.c")
txt = open(init_out, "r", encoding="utf-8").read()
if "aegis_xlorie_set_initial_mode" not in txt:
    txt = txt.replace(
        "void ddxReady(void) {",
        """extern void aegis_xlorie_on_ready(void) __attribute__((weak));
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

void ddxReady(void) {
    if (aegis_xlorie_on_ready) aegis_xlorie_on_ready();""",
        1,
    )
    txt = txt.replace(
        "SetNotifyFd(eventFd, lorieWorkingQueueCallback, X_NOTIFY_READ, NULL);",
        "SetNotifyFd(eventFd, lorieWorkingQueueCallback, X_NOTIFY_READ, NULL);\n    if (g_aegis_vsync_fd >= 0) SetNotifyFd(g_aegis_vsync_fd, aegisVsyncNotifyCallback, X_NOTIFY_READ, NULL);\n    if (g_aegis_resize_fd >= 0) SetNotifyFd(g_aegis_resize_fd, aegisResizeNotifyCallback, X_NOTIFY_READ, NULL);\n    if (aegis_xlorie_register_input_fds) aegis_xlorie_register_input_fds();",
        1,
    )
    txt = txt.replace(
        "mmHeight = ((double) (mode->mode.width)) * 25.4 / monitorResolution;",
        "mmHeight = ((double) (mode->mode.height)) * 25.4 / monitorResolution;",
        1,
    )
    txt, n_rr = re.subn(
        r"RROutputSetModes\(output, &mode, 1, 0\);\n(\s*)RRCrtcNotify\(RRFirstEnabledCrtc\(pScreen\), mode, 0, 0, RR_Rotate_0, NULL, 1, &output\);\n\s*RRScreenSizeSet\(pScreen, mode->mode\.width, mode->mode\.height, mmWidth, mmHeight\);",
        r"RRScreenSizeSet(pScreen, mode->mode.width, mode->mode.height, mmWidth, mmHeight);\n\1RROutputSetModes(output, &mode, 1, 0);\n\1RRCrtcNotify(RRFirstEnabledCrtc(pScreen), mode, 0, 0, RR_Rotate_0, NULL, 1, &output);\n\1RRTellChanged(pScreen);",
        txt,
        count=1,
    )
    assert n_rr == 1, "Failed to patch lorieConfigureNotify RandR 1.2 order in InitOutput.c"
    txt = txt.replace(
        "modeinfo.hTotal     = info->htotal;",
        """modeinfo.hTotal     = info->htotal;
    if (width > 0 && modeinfo.width != (CARD16)width) {
        int diff = width - (int)modeinfo.width;
        modeinfo.width = (CARD16)width;
        modeinfo.hSyncStart += diff;
        modeinfo.hSyncEnd += diff;
        modeinfo.hTotal += diff;
        snprintf(name, sizeof name, "%dx%d", width, height);
        modeinfo.nameLength = strlen(name);
    }""",
        1,
    )
    open(init_out, "w", encoding="utf-8").write(txt)

# (c) recipes/xserver.cmake: standalone headless 16KB PIE target aegis_xlorie
xserver_cmake = os.path.join(cpp_root, "recipes", "xserver.cmake")
txt = open(xserver_cmake, "r", encoding="utf-8").read()
if "add_executable(aegis_xlorie" not in txt:
    txt += f"""
# === AegisBox Standalone Headless 16KB PIE Target (GPLv3 process-isolated, zero JNI) ===
add_executable(aegis_xlorie
        "{aegis_main}"
        "{aegis_input}"
        "xserver/mi/miinitext.c"
        "xserver/hw/xquartz/keysym2ucs.c"
        "libxcvt/lib/libxcvt.c"
        "lorie/shm/shmem.c"
        "lorie/xserver/InitOutput.c"
        "lorie/xserver/InitInput.c"
        "lorie/xserver/InputXKB.c"
        "lorie/buffer.c"
        "lorie/workqueue.cpp")
target_include_directories(aegis_xlorie PRIVATE ${{inc}} "libxcvt/include" "lorie" "{aegis_cpp_dir}")
target_compile_options(aegis_xlorie PRIVATE ${{compile_options}} $<$<COMPILE_LANGUAGE:C>:${{c_only_compile_options}}> $<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions;-fno-rtti>)
target_link_options(aegis_xlorie PRIVATE "-pie" "-nostdlib++" "-Wl,--as-needed" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
target_link_libraries(aegis_xlorie "-Wl,--whole-archive" ${{XSERVER_LIBS}} "-Wl,--no-whole-archive" android log m z EGL GLESv2)
target_apply_patch(aegis_xlorie "${{CMAKE_CURRENT_SOURCE_DIR}}/xserver" "${{CMAKE_CURRENT_SOURCE_DIR}}/patches/xserver.patch")
target_apply_patch(aegis_xlorie "${{CMAKE_CURRENT_SOURCE_DIR}}/libepoxy" "${{CMAKE_CURRENT_SOURCE_DIR}}/patches/libepoxy.patch")
"""
    open(xserver_cmake, "w", encoding="utf-8").write(txt)
print(">>> Applied idempotent headless PIE patches to termux-x11")
PYEOF

for abi in arm64-v8a x86_64; do
  build_dir="$THIRD_PARTY_DIR/build-xlorie-$abi"
  if [[ "$CLEAN" -eq 1 ]]; then
    rm -rf "$build_dir"
  fi
  echo ">>> [$abi] Configuring & building headless 16KB PIE aegis_xlorie..."
  "$CMAKE_BIN" -S "$CPP_ROOT" -B "$build_dir" -G Ninja \
    "-DCMAKE_TOOLCHAIN_FILE=$TOOLCHAIN" \
    "-DCMAKE_MAKE_PROGRAM=$NINJA_BIN" \
    "-DANDROID_ABI=$abi" \
    "-DANDROID_PLATFORM=android-33" \
    "-DCMAKE_BUILD_TYPE=Release" \
    "-DCMAKE_C_FLAGS=-O2 -fPIE" \
    "-DCMAKE_EXE_LINKER_FLAGS=-pie -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

  "$CMAKE_BIN" --build "$build_dir" --target aegis_xlorie --parallel

  jni_dst_dir="$ROOT/android/app/src/main/jniLibs/$abi"
  mkdir -p "$jni_dst_dir"
  jni_dst="$jni_dst_dir/libaegis_xlorie.so"
  cp "$build_dir/aegis_xlorie" "$jni_dst"
  "$STRIP" --strip-unneeded "$jni_dst"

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
  echo "  [OK] $abi/libaegis_xlorie.so (16KB aligned PIE)"
done

echo ">>> Standalone headless 16KB PIE libaegis_xlorie.so built cleanly for arm64-v8a & x86_64!"
