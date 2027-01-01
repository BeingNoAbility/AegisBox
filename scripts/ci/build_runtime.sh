#!/usr/bin/env bash
# Reproducible Linux/macOS native 16KB-aligned runtime build for AegisBox (arm64-v8a + x86_64).
# Compiles Rust host daemon + static 16KB Bionic helpers + zero-libc SysV SHM + C++20 Vulkan presenter
# + pinned upstream virglrenderer and headless Xlorie (skipping already-cached virgl/Xlorie binaries).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must be set to Android NDK r28+}"

HOST_TAG="linux-x86_64"
if [[ "$(uname -s)" == "Darwin" ]]; then
  HOST_TAG="darwin-x86_64"
fi
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CLANG_LIB_ROOT="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/lib/clang"

export CC_aarch64_linux_android="$NDK_BIN/aarch64-linux-android33-clang"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"
export CC_x86_64_linux_android="$NDK_BIN/x86_64-linux-android33-clang"
export AR_x86_64_linux_android="$NDK_BIN/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android33-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$NDK_BIN/llvm-ar"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$NDK_BIN/x86_64-linux-android33-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_AR="$NDK_BIN/llvm-ar"

echo ">>> 1/5 Building 16KB-aligned host daemon aegisd (arm64-v8a + x86_64)..."
(
  cd "$ROOT/runtime"
  unset RUSTFLAGS
  cargo build --release -p aegisd --target aarch64-linux-android
  cargo build --release -p aegisd --target x86_64-linux-android
)

echo ">>> 2/5 Building 100% static 16KB Bionic guest helpers (aegis-init, aegis-sudo, aegis-oci)..."
RT_ARM="$(find "$CLANG_LIB_ROOT" -name 'libclang_rt.builtins-aarch64-android.a' | head -n1)"
RT_X64="$(find "$CLANG_LIB_ROOT" -name 'libclang_rt.builtins-x86_64-android.a' | head -n1)"
[[ -n "$RT_ARM" && -n "$RT_X64" ]] || { echo "libclang_rt.builtins-*-android.a not found under $CLANG_LIB_ROOT" >&2; exit 1; }

(
  cd "$ROOT/runtime"
  RUSTFLAGS="-C target-feature=+crt-static -C link-arg=-static -C link-arg=$RT_ARM -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384" \
    cargo build --release -p aegis-init -p aegis-sudo -p aegis-oci --target aarch64-linux-android
  RUSTFLAGS="-C target-feature=+crt-static -C link-arg=-static -C link-arg=$RT_X64 -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384" \
    cargo build --release -p aegis-init -p aegis-sudo -p aegis-oci --target x86_64-linux-android
)

ARM_DIR="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
X64_DIR="$ROOT/android/app/src/main/jniLibs/x86_64"
mkdir -p "$ARM_DIR" "$X64_DIR"

cp "$ROOT/runtime/target/aarch64-linux-android/release/aegisd"     "$ARM_DIR/libaegisd.so"
cp "$ROOT/runtime/target/x86_64-linux-android/release/aegisd"      "$X64_DIR/libaegisd.so"
cp "$ROOT/runtime/target/aarch64-linux-android/release/aegis-init" "$ARM_DIR/libaegis_init.so"
cp "$ROOT/runtime/target/x86_64-linux-android/release/aegis-init"  "$X64_DIR/libaegis_init.so"
cp "$ROOT/runtime/target/aarch64-linux-android/release/aegis-sudo" "$ARM_DIR/libaegis_sudo.so"
cp "$ROOT/runtime/target/x86_64-linux-android/release/aegis-sudo"  "$X64_DIR/libaegis_sudo.so"
cp "$ROOT/runtime/target/aarch64-linux-android/release/aegis-oci"  "$ARM_DIR/libaegis_oci.so"
cp "$ROOT/runtime/target/x86_64-linux-android/release/aegis-oci"   "$X64_DIR/libaegis_oci.so"

echo ">>> 3/5 Building zero-libc libaegis_sysvshm.so & C++20 libaegis_presenter.so..."
CPP_DIR="$ROOT/android/app/src/main/cpp"

"$NDK_BIN/aarch64-linux-android33-clang" -O2 -shared -fPIC -nostdlib -fno-stack-protector -fno-builtin -mno-outline-atomics \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,--soname,libaegis-sysvshm.so -Wl,--no-undefined \
  "$CPP_DIR/aegis_sysvshm.c" -o "$ARM_DIR/libaegis_sysvshm.so"

"$NDK_BIN/x86_64-linux-android33-clang" -O2 -shared -fPIC -nostdlib -fno-stack-protector -fno-builtin \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,--soname,libaegis-sysvshm.so -Wl,--no-undefined \
  "$CPP_DIR/aegis_sysvshm.c" -o "$X64_DIR/libaegis_sysvshm.so"

"$NDK_BIN/aarch64-linux-android33-clang++" -O2 -std=c++20 -fPIE -pie \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -static-libstdc++ \
  "-I$CPP_DIR" "$CPP_DIR/aegis_presenter_main.cpp" "$CPP_DIR/presenter_x11.cpp" "$CPP_DIR/presenter_xlorie_input.cpp" "$CPP_DIR/presenter_vulkan.cpp" "$CPP_DIR/presenter_clipboard.cpp" "$CPP_DIR/presenter_clipboard_recv.cpp" \
  -landroid -lvulkan -llog -o "$ARM_DIR/libaegis_presenter.so"

"$NDK_BIN/x86_64-linux-android33-clang++" -O2 -std=c++20 -fPIE -pie \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -static-libstdc++ \
  "-I$CPP_DIR" "$CPP_DIR/aegis_presenter_main.cpp" "$CPP_DIR/presenter_x11.cpp" "$CPP_DIR/presenter_xlorie_input.cpp" "$CPP_DIR/presenter_vulkan.cpp" "$CPP_DIR/presenter_clipboard.cpp" "$CPP_DIR/presenter_clipboard_recv.cpp" \
  -landroid -lvulkan -llog -o "$X64_DIR/libaegis_presenter.so"

echo ">>> 4/5 Ensuring upstream virglrenderer (libaegis_virgl.so)..."
if [[ ! -f "$ARM_DIR/libaegis_virgl.so" || ! -f "$X64_DIR/libaegis_virgl.so" ]]; then
  bash "$ROOT/scripts/ci/build_virgl.sh"
else
  echo "  [CACHE HIT] libaegis_virgl.so already present for arm64-v8a & x86_64"
fi

echo ">>> 5/5 Ensuring standalone headless Xlorie (libaegis_xlorie.so)..."
XLORIE_MAIN="$CPP_DIR/aegis_xlorie_main.c"
XLORIE_CTRL="$CPP_DIR/aegis_xlorie_ctrl.h"
XLORIE_INPUT="$CPP_DIR/aegis_xlorie_input.c"
DISPLAY_PROTO="$CPP_DIR/aegis_display_proto.h"
XLORIE_SCRIPT="$ROOT/scripts/ci/build_xlorie.sh"
if [[ ! -f "$ARM_DIR/libaegis_xlorie.so" || ! -f "$X64_DIR/libaegis_xlorie.so" || \
      "$XLORIE_MAIN" -nt "$ARM_DIR/libaegis_xlorie.so" || "$XLORIE_MAIN" -nt "$X64_DIR/libaegis_xlorie.so" || \
      "$XLORIE_CTRL" -nt "$ARM_DIR/libaegis_xlorie.so" || "$XLORIE_CTRL" -nt "$X64_DIR/libaegis_xlorie.so" || \
      "$XLORIE_INPUT" -nt "$ARM_DIR/libaegis_xlorie.so" || "$XLORIE_INPUT" -nt "$X64_DIR/libaegis_xlorie.so" || \
      "$DISPLAY_PROTO" -nt "$ARM_DIR/libaegis_xlorie.so" || "$DISPLAY_PROTO" -nt "$X64_DIR/libaegis_xlorie.so" || \
      "$XLORIE_SCRIPT" -nt "$ARM_DIR/libaegis_xlorie.so" || "$XLORIE_SCRIPT" -nt "$X64_DIR/libaegis_xlorie.so" ]]; then
  bash "$XLORIE_SCRIPT"
else
  echo "  [CACHE HIT] libaegis_xlorie.so already up to date for arm64-v8a & x86_64"
fi

echo ">>> All 16KB-aligned native runtime binaries are ready in android/app/src/main/jniLibs/"
