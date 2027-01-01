#!/usr/bin/env bash
# Build, verify, and package AegisBox's official dual-libc (glibc + musl) AArch64
# Adreno Turnip KGSL Vulkan ICD (libvulkan_freedreno.so) from pinned upstream Mesa.
#
# Modes:
#   --mode container-glibc  Run inside ubuntu:22.04 (aarch64) container -> $OUT_DIR/glibc/libvulkan_freedreno.so
#   --mode container-musl   Run inside alpine:3.21 (aarch64) container  -> $OUT_DIR/musl/libvulkan_freedreno.so
#   --mode package          Combine verified glibc + musl variants into zip, turnip-manifest.json, SHA256SUMS.txt
#   --mode docker-all       Run container-glibc, container-musl, and package end-to-end on an arm64 Docker host
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

MODE=""
MESA_VERSION="${MESA_VERSION:-26.3.3}"
RELEASE_REVISION="${RELEASE_REVISION:-r1}"
OUT_DIR="${OUT_DIR:-${PWD}/out}"
DIST_DIR="${DIST_DIR:-${PWD}/dist}"
WORK_DIR="${WORK_DIR:-${RUNNER_TEMP:-/tmp}/aegis-turnip-work}"
CACHE_DIR="${CACHE_DIR:-${RUNNER_TEMP:-/tmp}/aegis-turnip-cache}"
MESA_TARBALL_SHA256="${MESA_TARBALL_SHA256:-}"

# Pinned upstream checksums
PINNED_MESA_26_3_3_SHA256="36d5dd6f96244ceb3ab27e93cd20da63c8c57800151d032955d4d7adc81df025"
GLSLANG_VERSION="15.1.0"
GLSLANG_TARBALL_SHA256="4bdcd8cdb330313f0d4deed7be527b0ac1c115ff272e492853a6e98add61b4bc"

usage() {
  cat >&2 <<EOF
Usage: $0 --mode <container-glibc|container-musl|package|docker-all> [options]

Options:
  --mesa-version <ver>        Upstream Mesa version (default: ${MESA_VERSION})
  --release-revision <rev>    AegisBox packaging revision (default: ${RELEASE_REVISION})
  --out-dir <dir>             Directory holding glibc/ and musl/ .so outputs (default: ${OUT_DIR})
  --dist-dir <dir>            Directory for packaged zip, manifest, SHA256SUMS (default: ${DIST_DIR})
  --work-dir <dir>            Scratch build directory (default: ${WORK_DIR})
  --cache-dir <dir>           Cache directory for source tarballs and glslang (default: ${CACHE_DIR})
EOF
  exit 2
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode)
      MODE="${2:-}"; shift 2 ;;
    --mesa-version)
      MESA_VERSION="${2:-}"; shift 2 ;;
    --release-revision)
      RELEASE_REVISION="${2:-}"; shift 2 ;;
    --out-dir)
      OUT_DIR="${2:-}"; shift 2 ;;
    --dist-dir)
      DIST_DIR="${2:-}"; shift 2 ;;
    --work-dir)
      WORK_DIR="${2:-}"; shift 2 ;;
    --cache-dir)
      CACHE_DIR="${2:-}"; shift 2 ;;
    -h|--help)
      usage ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      usage ;;
  esac
done

[[ -n "$MODE" ]] || usage

TURNIP_VERSION="${TURNIP_VERSION:-${MESA_VERSION}-${RELEASE_REVISION}}"

if [[ -z "$MESA_TARBALL_SHA256" && "$MESA_VERSION" == "26.3.3" ]]; then
  MESA_TARBALL_SHA256="$PINNED_MESA_26_3_3_SHA256"
fi

run_python() {
  if command -v python3 >/dev/null 2>&1 && python3 -c "import sys" >/dev/null 2>&1; then
    python3 "$@"
  else
    python "$@"
  fi
}

verify_sha256() {
  local file="$1"
  local expected
  local actual
  expected="$(printf '%s' "$2" | tr 'A-F' 'a-f')"
  actual="$(sha256sum "$file" | awk '{print $1}' | tr 'A-F' 'a-f')"
  if [[ "$actual" != "$expected" ]]; then
    echo "ERROR: SHA-256 mismatch for $file: expected=${expected} actual=${actual}" >&2
    exit 1
  fi
}

fetch_mesa_source() {
  local tarball="$CACHE_DIR/mesa-${MESA_VERSION}.tar.xz"
  local url="https://archive.mesa3d.org/mesa-${MESA_VERSION}.tar.xz"
  mkdir -p "$CACHE_DIR" "$WORK_DIR"

  if [[ ! -f "$tarball" ]]; then
    echo ">>> Downloading Mesa ${MESA_VERSION} from ${url} ..."
    curl -fsSL --retry 3 --retry-delay 3 "$url" -o "${tarball}.tmp"
    mv "${tarball}.tmp" "$tarball"
    chmod 0644 "$tarball"
    chmod -R a+rX "$CACHE_DIR"
  else
    echo ">>> Reusing cached tarball: $tarball"
  fi

  if [[ -n "$MESA_TARBALL_SHA256" ]]; then
    verify_sha256 "$tarball" "$MESA_TARBALL_SHA256"
    echo ">>> Verified Mesa ${MESA_VERSION} SHA-256: ${MESA_TARBALL_SHA256}"
  else
    echo ">>> NOTE: Custom MESA_VERSION=${MESA_VERSION} without MESA_TARBALL_SHA256 override; computed SHA-256:"
    sha256sum "$tarball"
  fi

  local src_dir="$WORK_DIR/mesa-${MESA_VERSION}"
  rm -rf "$src_dir"
  tar -xf "$tarball" -C "$WORK_DIR"
  [[ -d "$src_dir" ]] || { echo "ERROR: Expected extracted directory $src_dir" >&2; exit 1; }
  MESA_SRC="$src_dir"
}

ensure_glslang_ubuntu22() {
  # Ubuntu 22.04 apt glslang-tools is 11.8.0, but Mesa 26.3.x requires glslang >= 12.2 for BVH shaders.
  local glslang_bin_dir="$CACHE_DIR/glslang-${GLSLANG_VERSION}-arm64/bin"
  if [[ -x "$glslang_bin_dir/glslangValidator" ]]; then
    echo ">>> Reusing cached glslangValidator (${GLSLANG_VERSION}) from $glslang_bin_dir"
    export PATH="$glslang_bin_dir:$PATH"
    glslangValidator --version
    return 0
  fi

  local tarball="$CACHE_DIR/glslang-${GLSLANG_VERSION}.tar.gz"
  local url="https://github.com/KhronosGroup/glslang/archive/refs/tags/${GLSLANG_VERSION}.tar.gz"
  mkdir -p "$CACHE_DIR" "$WORK_DIR"

  if [[ ! -f "$tarball" ]]; then
    echo ">>> Downloading pinned glslang ${GLSLANG_VERSION} ..."
    curl -fsSL --retry 3 --retry-delay 3 "$url" -o "${tarball}.tmp"
    mv "${tarball}.tmp" "$tarball"
  fi
  verify_sha256 "$tarball" "$GLSLANG_TARBALL_SHA256"

  local src_dir="$WORK_DIR/glslang-${GLSLANG_VERSION}"
  local bld_dir="$WORK_DIR/build-glslang-${GLSLANG_VERSION}"
  rm -rf "$src_dir" "$bld_dir"
  tar -xzf "$tarball" -C "$WORK_DIR"

  echo ">>> Building standalone glslang ${GLSLANG_VERSION} (ENABLE_OPT=OFF) ..."
  cmake -S "$src_dir" -B "$bld_dir" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=OFF \
    -DBUILD_TESTING=OFF \
    -DENABLE_CTEST=OFF \
    -DENABLE_OPT=OFF \
    -DENABLE_GLSLANG_BINARIES=ON
  cmake --build "$bld_dir" --target glslang-standalone --parallel "$(nproc)"

  mkdir -p "$glslang_bin_dir"
  cp -f "$bld_dir/StandAlone/glslang" "$glslang_bin_dir/glslang"
  chmod 0755 "$glslang_bin_dir/glslang"
  ln -sf glslang "$glslang_bin_dir/glslangValidator"
  chmod -R a+rX "$CACHE_DIR"
  rm -rf "$src_dir" "$bld_dir"

  export PATH="$glslang_bin_dir:$PATH"
  glslangValidator --version
}

configure_and_build_turnip() {
  local variant="$1"
  local build_dir="$WORK_DIR/build-${variant}"
  local stage_dir="$WORK_DIR/stage-${variant}"
  local out_variant_dir="$OUT_DIR/${variant}"

  # Apply AegisBox's 4 MIT Turnip KGSL + X11 DRI3 patches and verify idempotency.
  run_python "$ROOT/scripts/ci/apply_turnip_patches.py" "$MESA_SRC"
  run_python "$ROOT/scripts/ci/apply_turnip_patches.py" "$MESA_SRC"

  rm -rf "$build_dir" "$stage_dir"
  mkdir -p "$out_variant_dir"

  # Keep zlib dynamic (libz.so.1 is universal on glibc & musl distros and avoids non-PIC libz.a issues).
  # Statically embed libstdc++ and libgcc, excluding ONLY their archive symbols so zero C++ runtime
  # ABI leaks while preserving Mesa's libvulkan_runtime.a ICD exports (vk_icdNegotiateLoaderICDInterfaceVersion).
  local excl_libs="libstdc++.a:libstdc++_nonshared.a:libsupc++.a:libgcc.a:libgcc_eh.a"
  local c_link_args="['-Wl,-z,max-page-size=16384','-Wl,-z,common-page-size=16384','-static-libgcc','-Wl,--as-needed','-Wl,--exclude-libs,${excl_libs}']"
  local cpp_link_args="['-Wl,-z,max-page-size=16384','-Wl,-z,common-page-size=16384','-static-libstdc++','-static-libgcc','-Wl,--as-needed','-Wl,--exclude-libs,${excl_libs}']"

  echo ">>> [${variant}] Configuring lean Turnip KGSL (Mesa ${MESA_VERSION}) ..."
  meson setup "$build_dir" "$MESA_SRC" \
    --prefix=/usr \
    --libdir=lib \
    -Dplatforms=x11 \
    -Dvulkan-drivers=freedreno \
    -Dfreedreno-kmds=kgsl \
    -Dgallium-drivers= \
    -Dtools= \
    -Dglx=disabled \
    -Degl=disabled \
    -Dgles1=disabled \
    -Dgles2=disabled \
    -Dopengl=false \
    -Dgbm=disabled \
    -Dglvnd=disabled \
    -Dxlib-lease=disabled \
    -Dvulkan-layers= \
    -Dllvm=disabled \
    -Dzstd=disabled \
    -Dxmlconfig=disabled \
    -Dexpat=disabled \
    -Ddisplay-info=disabled \
    -Dallow-kcmp=disabled \
    -Dvalgrind=disabled \
    -Dlibunwind=disabled \
    -Dlmsensors=disabled \
    -Dandroid-libbacktrace=disabled \
    -Dintel-rt=disabled \
    -Dmicrosoft-clc=disabled \
    -Dbuild-tests=false \
    -Dbuildtype=release \
    -Dstrip=true \
    -Dc_link_args="$c_link_args" \
    -Dcpp_link_args="$cpp_link_args"

  echo ">>> [${variant}] Compiling libvulkan_freedreno.so ..."
  meson compile -C "$build_dir" src/freedreno/vulkan/libvulkan_freedreno.so -j "$(nproc)"

  local built_so="$build_dir/src/freedreno/vulkan/libvulkan_freedreno.so"
  [[ -f "$built_so" ]] || { echo "ERROR: libvulkan_freedreno.so not produced for ${variant}" >&2; exit 1; }

  local dst_so="$out_variant_dir/libvulkan_freedreno.so"
  cp -f "$built_so" "$dst_so"
  strip --strip-unneeded "$dst_so"
  chmod 0644 "$dst_so"
  chmod -R a+rX "$OUT_DIR"

  echo ">>> [${variant}] Running strict ELF & ABI verification gate ..."
  run_python "$ROOT/scripts/ci/verify_turnip_elf.py" --variant "$variant" "$dst_so"
}

run_container_glibc() {
  export DEBIAN_FRONTEND=noninteractive
  echo ">>> [glibc] Installing minimal Ubuntu 22.04 build dependencies (no libdrm/wayland/zstd/expat/llvm) ..."
  apt-get update
  apt-get install -y --no-install-recommends \
    build-essential \
    ca-certificates \
    curl \
    diffutils \
    flex \
    bison \
    ninja-build \
    pkg-config \
    python3 \
    python3-mako \
    python3-packaging \
    python3-pip \
    python3-yaml \
    xz-utils \
    zlib1g-dev \
    libx11-dev \
    libx11-xcb-dev \
    libxcb-dri3-dev \
    libxcb-present-dev \
    libxcb-sync-dev \
    libxcb-shm0-dev \
    libxcb-xfixes0-dev \
    libxcb-randr0-dev \
    libxshmfence-dev \
    x11proto-dev

  # Ubuntu 22.04 apt ships Meson 0.61.2 (Mesa 26.3 needs >=1.5.0) and CMake 3.22.1 (glslang 15.1 needs >=3.27).
  python3 -m pip install --no-cache-dir 'meson>=1.5.0,<2.0' 'cmake>=3.27,<4.0'
  meson --version
  cmake --version

  ensure_glslang_ubuntu22
  fetch_mesa_source
  configure_and_build_turnip "glibc"
}

run_container_musl() {
  echo ">>> [musl] Installing minimal Alpine 3.21 build dependencies (no libdrm/wayland/zstd/expat/llvm) ..."
  apk add --no-cache \
    bash \
    binutils \
    bison \
    build-base \
    curl \
    diffutils \
    flex \
    g++ \
    glslang \
    libstdc++-dev \
    libx11-dev \
    libxcb-dev \
    libxshmfence-dev \
    meson \
    ninja \
    pkgconf \
    py3-mako \
    py3-packaging \
    py3-yaml \
    python3 \
    tar \
    xorgproto \
    xz \
    zlib-dev

  meson --version
  glslangValidator --version

  fetch_mesa_source
  configure_and_build_turnip "musl"
}

run_package() {
  local glibc_so="$OUT_DIR/glibc/libvulkan_freedreno.so"
  local musl_so="$OUT_DIR/musl/libvulkan_freedreno.so"
  [[ -f "$glibc_so" ]] || { echo "ERROR: Missing glibc binary: $glibc_so" >&2; exit 1; }
  [[ -f "$musl_so" ]] || { echo "ERROR: Missing musl binary: $musl_so" >&2; exit 1; }

  # Re-run ELF verification on the host if readelf is available.
  if command -v readelf >/dev/null 2>&1 || command -v llvm-readelf >/dev/null 2>&1; then
    run_python "$ROOT/scripts/ci/verify_turnip_elf.py" --variant glibc "$glibc_so"
    run_python "$ROOT/scripts/ci/verify_turnip_elf.py" --variant musl "$musl_so"
  fi

  mkdir -p "$DIST_DIR"
  local asset_name="aegis-turnip-kgsl-${TURNIP_VERSION}-aarch64.zip"
  local zip_path="$DIST_DIR/${asset_name}"
  local manifest_path="$DIST_DIR/turnip-manifest.json"
  local sums_path="$DIST_DIR/SHA256SUMS.txt"

  run_python - "$glibc_so" "$musl_so" "$zip_path" "$manifest_path" "$sums_path" "$TURNIP_VERSION" "$MESA_VERSION" "$asset_name" <<'PYEOF'
import hashlib
import json
import pathlib
import sys
import zipfile

glibc_so = pathlib.Path(sys.argv[1])
musl_so = pathlib.Path(sys.argv[2])
zip_path = pathlib.Path(sys.argv[3])
manifest_path = pathlib.Path(sys.argv[4])
sums_path = pathlib.Path(sys.argv[5])
version = sys.argv[6]
mesa_version = sys.argv[7]
asset_name = sys.argv[8]


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().lower()


entries = [
    ("glibc", "glibc/libvulkan_freedreno.so", glibc_so),
    ("musl", "musl/libvulkan_freedreno.so", musl_so),
]

# Build deterministic zip containing ONLY glibc/libvulkan_freedreno.so and musl/libvulkan_freedreno.so.
with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
    for _, arcname, src in entries:
        info = zipfile.ZipInfo(filename=arcname, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        info.external_attr = (0o100644 << 16)
        zf.writestr(info, src.read_bytes())

# Sanity check exact archive members.
with zipfile.ZipFile(zip_path, "r") as zf:
    names = zf.namelist()
    expected_names = ["glibc/libvulkan_freedreno.so", "musl/libvulkan_freedreno.so"]
    if names != expected_names:
        raise SystemExit(f"ERROR: Unexpected zip members: {names} != {expected_names}")

variants = {}
for variant, arcname, src in entries:
    variants[variant] = {
        "path": arcname,
        "sha256": sha256_file(src),
        "size_bytes": src.stat().st_size,
    }

zip_sha256 = sha256_file(zip_path)
manifest = {
    "schema_version": 1,
    "version": version,
    "mesa_version": mesa_version,
    "arch": "aarch64",
    "asset_filename": asset_name,
    "size_bytes": zip_path.stat().st_size,
    "sha256": zip_sha256,
    "variants": variants,
}

manifest_text = json.dumps(manifest, indent=2) + "\n"
with manifest_path.open("w", encoding="utf-8", newline="\n") as fh:
    fh.write(manifest_text)

manifest_sha256 = sha256_file(manifest_path)
sums_lines = [
    f"{zip_sha256}  {asset_name}\n",
    f"{manifest_sha256}  turnip-manifest.json\n",
]
with sums_path.open("w", encoding="utf-8", newline="\n") as fh:
    fh.writelines(sums_lines)

print(f">>> Packaged {zip_path.name} ({zip_path.stat().st_size} bytes, sha256={zip_sha256})")
print(manifest_text.rstrip())
PYEOF

  (
    cd "$DIST_DIR"
    sha256sum -c SHA256SUMS.txt
  )
}

run_docker_all() {
  mkdir -p "$OUT_DIR" "$DIST_DIR" "$CACHE_DIR"

  echo ">>> [docker-all] Building glibc variant inside ubuntu:22.04 ..."
  docker run --rm \
    -v "$ROOT:/src:ro" \
    -v "$OUT_DIR:/out" \
    -v "$CACHE_DIR:/cache" \
    -e "MESA_VERSION=$MESA_VERSION" \
    -e "RELEASE_REVISION=$RELEASE_REVISION" \
    -e "MESA_TARBALL_SHA256=$MESA_TARBALL_SHA256" \
    ubuntu:22.04 \
    bash /src/scripts/ci/build_turnip_kgsl.sh \
      --mode container-glibc \
      --out-dir /out \
      --work-dir /tmp/turnip-work \
      --cache-dir /cache

  echo ">>> [docker-all] Building musl variant inside alpine:3.21 ..."
  docker run --rm \
    -v "$ROOT:/src:ro" \
    -v "$OUT_DIR:/out" \
    -v "$CACHE_DIR:/cache" \
    -e "MESA_VERSION=$MESA_VERSION" \
    -e "RELEASE_REVISION=$RELEASE_REVISION" \
    -e "MESA_TARBALL_SHA256=$MESA_TARBALL_SHA256" \
    alpine:3.21 \
    sh -c 'apk add --no-cache bash && exec bash /src/scripts/ci/build_turnip_kgsl.sh --mode container-musl --out-dir /out --work-dir /tmp/turnip-work --cache-dir /cache'

  run_package
}

case "$MODE" in
  container-glibc)
    run_container_glibc ;;
  container-musl)
    run_container_musl ;;
  package)
    run_package ;;
  docker-all)
    run_docker_all ;;
  *)
    echo "ERROR: Invalid --mode '$MODE'" >&2
    usage ;;
esac
