#!/usr/bin/env bash
# Verify 16KB ELF alignment & page-offset congruence, zero-libc SysV SHM invariants,
# PIE PT_INTERP on host executables, and 100% static Bionic on guest helpers for every APK passed.
set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <apk-path> [<apk-path> ...]" >&2
  exit 2
fi

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must be set}"
HOST_TAG="linux-x86_64"
if [[ "$(uname -s)" == "Darwin" ]]; then
  HOST_TAG="darwin-x86_64"
fi
READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin/llvm-readelf"

PYTHON_BIN="python3"
if ! "$PYTHON_BIN" -c "import sys" >/dev/null 2>&1; then
  PYTHON_BIN="python"
fi

"$PYTHON_BIN" - "$READELF" "$@" <<'PYEOF'
import os, re, shutil, subprocess, sys, tempfile, zipfile

readelf = sys.argv[1]
apks = sys.argv[2:]
pie_bins = {"libaegisd.so", "libaegis_presenter.so", "libaegis_virgl.so", "libaegis_xlorie.so"}
static_bins = {"libaegis_init.so", "libaegis_sudo.so", "libaegis_oci.so"}

for apk in apks:
    print(f">>> Auditing 16KB ELF invariants in {apk} ...")
    tmp = tempfile.mkdtemp(prefix="aegis_16kb_")
    try:
        with zipfile.ZipFile(apk, "r") as zf:
            so_entries = [m for m in zf.namelist() if m.startswith("lib/") and m.endswith(".so")]
            if not so_entries:
                raise SystemExit(f"ERROR: No .so entries found in {apk}")
            for m in sorted(so_entries):
                zf.extract(m, tmp)
                so_path = os.path.join(tmp, m)
                name = os.path.basename(so_path)
                abi = os.path.basename(os.path.dirname(so_path))

                phdrs = subprocess.check_output([readelf, "-l", so_path], text=True)
                loads = [l.strip() for l in phdrs.splitlines() if re.match(r"^\s*LOAD\s", l)]
                bad_align = 0
                bad_mod = 0
                for l in loads:
                    cols = l.split()
                    p_offset = int(cols[1], 16)
                    p_vaddr = int(cols[2], 16)
                    p_align = int(cols[-1], 16)
                    if p_align < 16384 or (p_align % 16384) != 0:
                        bad_align += 1
                    if (p_offset % 16384) != (p_vaddr % 16384):
                        bad_mod += 1
                print(f"  ELF 16KB: {abi}/{name} -> LOADs={len(loads)}, badAlign={bad_align}, badMod16K={bad_mod}")
                if bad_align > 0 or bad_mod > 0:
                    raise SystemExit(f"FAIL: 16KB alignment/congruence failed on {abi}/{name}")

                has_interp = any("INTERP" in l for l in phdrs.splitlines())
                dyn = subprocess.check_output([readelf, "-d", so_path], text=True)
                needed = [l for l in dyn.splitlines() if "NEEDED" in l]

                if name == "libaegis_sysvshm.so":
                    dynsym = subprocess.check_output([readelf, "--dyn-syms", so_path], text=True)
                    global_und = [
                        l for l in dynsym.splitlines()
                        if re.search(r"\bUND\b", l)
                        and not re.search(r"\bWEAK\b", l)
                        and not re.match(r"^\s*0:", l)
                    ]
                    bad_weak = [
                        l for l in dynsym.splitlines()
                        if re.search(r"\bWEAK\b.*\bUND\b", l)
                        and not re.search(r"(__errno_location|__errno)\s*$", l)
                    ]
                    print(f"    Zero-libc check: DT_NEEDED={len(needed)}, GLOBAL_UND={len(global_und)}, BAD_WEAK_UND={len(bad_weak)}")
                    if needed or global_und or bad_weak:
                        raise SystemExit(f"FAIL: libaegis_sysvshm.so violated zero-libc invariant ({abi})")

                if name in pie_bins and not has_interp:
                    raise SystemExit(f"FAIL: {abi}/{name} missing PT_INTERP")

                if name in static_bins and (has_interp or needed):
                    raise SystemExit(f"FAIL: {abi}/{name} must be 100% static (INTERP={has_interp}, NEEDED={len(needed)})")
        print(f">>> [PASS] {apk} ({len(so_entries)} native libraries verified)")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
PYEOF
