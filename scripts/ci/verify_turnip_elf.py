#!/usr/bin/env python3
"""Strict automated ELF & ABI gate for AegisBox Turnip KGSL (libvulkan_freedreno.so).

Verifies both glibc and musl AArch64 Vulkan ICD binaries against all Phase 2
committee invariants:
  1. ELF64 little-endian, ET_DYN, EM_AARCH64.
  2. Every PT_LOAD segment has p_align >= 0x4000, p_align % 0x4000 == 0,
     and p_offset % 0x4000 == p_vaddr % 0x4000 (Android 15/16+ 16KB safety).
  3. Required DT_NEEDED entries present (XCB DRI3/Present/X11-xcb + target libc).
  4. Forbidden DT_NEEDED entries absent (libstdc++, libdrm, Wayland, zstd, expat,
     LLVM, Android Bionic, and cross-libc contamination).
  5. For glibc: max GLIBC_* version requirement <= (2, 35) and zero GLIBCXX/CXXABI needs.
  6. Dynamic defined exports include vk_icdGetInstanceProcAddr and
     vk_icdNegotiateLoaderICDInterfaceVersion, with zero leaked C++ (_Z* / std::*) symbols.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import shutil
import struct
import subprocess
import sys

PAGE_SIZE_16K = 0x4000
ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
ET_DYN = 3
EM_AARCH64 = 183
PT_LOAD = 1

MAX_GLIBC_VERSION = (2, 35, 0)

REQUIRED_COMMON_NEEDED = (
    "libxcb-dri3.so.0",
    "libxcb-present.so.0",
    "libxcb.so.1",
    "libX11-xcb.so.1",
)

FORBIDDEN_EXACT_NEEDED = frozenset(
    {
        "libstdc++.so.6",
        "libdrm.so.2",
        "libwayland-client.so.0",
        "libzstd.so.1",
        "libexpat.so.1",
        # Android Bionic libraries must never appear in Linux guest ICDs
        "libc.so",
        "liblog.so",
        "libandroid.so",
        "libnativewindow.so",
    }
)

REQUIRED_ICD_EXPORTS = (
    "vk_icdGetInstanceProcAddr",
    "vk_icdNegotiateLoaderICDInterfaceVersion",
)


def parse_elf64_le_headers_pure_python(so_path: pathlib.Path) -> tuple[dict[str, int], list[tuple[int, int, int]]]:
    """Parse ELF64 LE header and PT_LOAD segments directly without external binaries."""
    data = so_path.read_bytes()
    if len(data) < 64 or data[:4] != ELF_MAGIC:
        raise ValueError(f"{so_path} is not a valid ELF file")

    ei_class = data[4]
    ei_data = data[5]
    if ei_class != ELFCLASS64 or ei_data != ELFDATA2LSB:
        raise ValueError(
            f"Expected ELF64 little-endian (class={ELFCLASS64}, data={ELFDATA2LSB}), "
            f"got class={ei_class}, data={ei_data}"
        )

    e_type, e_machine, _e_version, _e_entry, e_phoff, _e_shoff, _e_flags, _e_ehsize, e_phentsize, e_phnum = (
        struct.unpack_from("<HHIQQQIHHH", data, 16)
    )
    hdr = {
        "ei_class": ei_class,
        "ei_data": ei_data,
        "e_type": e_type,
        "e_machine": e_machine,
    }

    loads: list[tuple[int, int, int]] = []
    for idx in range(e_phnum):
        off = e_phoff + idx * e_phentsize
        if off + 56 > len(data):
            raise ValueError(f"Truncated program header {idx} in {so_path}")
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, off
        )
        if p_type == PT_LOAD:
            loads.append((p_offset, p_vaddr, p_align))

    return hdr, loads


def run_tool(cmd: list[str]) -> str:
    try:
        proc = subprocess.run(cmd, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    except FileNotFoundError as exc:
        raise RuntimeError(f"Required ELF inspection tool not found: {cmd[0]}") from exc
    except subprocess.CalledProcessError as exc:
        raise RuntimeError(
            f"Command failed ({exc.returncode}): {' '.join(cmd)}\n{exc.stderr.strip()}"
        ) from exc
    return proc.stdout


def parse_readelf_header(out: str) -> dict[str, str]:
    info: dict[str, str] = {}
    for line in out.splitlines():
        if ":" not in line:
            continue
        key, val = line.split(":", 1)
        info[key.strip()] = val.strip()
    return info


def parse_readelf_loads(out: str) -> list[tuple[int, int, int]]:
    loads: list[tuple[int, int, int]] = []
    for line in out.splitlines():
        m = re.match(r"^\s*LOAD\s+(0x[0-9a-fA-F]+)\s+(0x[0-9a-fA-F]+)\s+.*?(0x[0-9a-fA-F]+)\s*$", line)
        if m:
            loads.append((int(m.group(1), 16), int(m.group(2), 16), int(m.group(3), 16)))
    return loads


def parse_readelf_needed(out: str) -> list[str]:
    needed: list[str] = []
    for line in out.splitlines():
        m = re.search(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]", line)
        if m:
            needed.append(m.group(1).strip())
    return needed


def parse_version_needs(out: str) -> tuple[list[tuple[str, tuple[int, int, int]]], list[str]]:
    """Extract GLIBC_* version tuples and any GLIBCXX_*/CXXABI_* needs from readelf -V."""
    glibc_versions: list[tuple[str, tuple[int, int, int]]] = []
    cxx_versions: list[str] = []

    in_needs = False
    for line in out.splitlines():
        if re.search(r"Version needs section\s+'\.gnu\.version_r'", line):
            in_needs = True
            continue
        if in_needs and re.match(r"^(Version (symbols|definition)|$)", line.strip()):
            if line.strip().startswith("Version "):
                in_needs = False
                continue

        if not in_needs:
            continue

        for m in re.finditer(r"Name:\s+(GLIBC_(\d+)\.(\d+)(?:\.(\d+))?)", line):
            label = m.group(1)
            ver = (int(m.group(2)), int(m.group(3)), int(m.group(4) or 0))
            glibc_versions.append((label, ver))
        for m in re.finditer(r"Name:\s+((?:GLIBCXX|CXXABI)_[^\s]+)", line):
            cxx_versions.append(m.group(1))

    return glibc_versions, cxx_versions


def parse_nm_defined_exports(out: str) -> list[str]:
    """Parse `nm -D --defined-only` output into clean symbol names."""
    exports: list[str] = []
    for line in out.splitlines():
        parts = line.strip().split()
        if len(parts) < 2:
            continue
        # Standard format: "<addr> <type> <name>" (or "<type> <name>" when addr omitted)
        sym = parts[-1]
        # Strip version suffixes such as @@VK_ICD or @Base
        sym = sym.split("@", 1)[0]
        if sym:
            exports.append(sym)
    return exports


def parse_readelf_dynsym_defined_exports(out: str) -> list[str]:
    """Fallback parser using `readelf --dyn-syms -W` when `nm` is unavailable."""
    exports: list[str] = []
    for line in out.splitlines():
        m = re.match(
            r"^\s*\d+:\s+[0-9a-fA-F]+\s+\d+\s+\S+\s+(GLOBAL|WEAK)\s+\S+\s+(\S+)\s+(\S+)",
            line,
        )
        if not m:
            continue
        ndx = m.group(2)
        if ndx == "UND":
            continue
        sym = m.group(3).split("@", 1)[0]
        if sym:
            exports.append(sym)
    return exports


def check_glibc_version_ceiling(
    glibc_versions: list[tuple[str, tuple[int, int, int]]],
    max_version: tuple[int, int, int] = MAX_GLIBC_VERSION,
) -> list[str]:
    errors: list[str] = []
    if not glibc_versions:
        errors.append("No GLIBC_* version requirements found in .gnu.version_r (unexpected for glibc build)")
        return errors
    for label, ver in glibc_versions:
        if ver > max_version:
            errors.append(
                f"GLIBC version requirement {label} exceeds maximum allowed "
                f"GLIBC_{max_version[0]}.{max_version[1]}"
            )
    return errors


def check_exports(exports: list[str]) -> list[str]:
    errors: list[str] = []
    export_set = set(exports)
    for req in REQUIRED_ICD_EXPORTS:
        if req not in export_set:
            errors.append(f"Missing required Vulkan ICD export: {req}")

    leaked_cpp = sorted(
        sym for sym in export_set if sym.startswith("_Z") or "std::" in sym
    )
    if leaked_cpp:
        preview = ", ".join(leaked_cpp[:10])
        suffix = f" (+{len(leaked_cpp) - 10} more)" if len(leaked_cpp) > 10 else ""
        errors.append(f"Leaked C++ dynamic export symbol(s): {preview}{suffix}")
    return errors


def check_needed(needed: list[str], variant: str) -> list[str]:
    errors: list[str] = []
    needed_set = set(needed)

    for req in REQUIRED_COMMON_NEEDED:
        if req not in needed_set:
            errors.append(f"Missing required DT_NEEDED library: {req}")

    if variant == "glibc":
        if "libc.so.6" not in needed_set:
            errors.append("Missing required glibc DT_NEEDED library: libc.so.6")
        for bad_musl in ("libc.musl-aarch64.so.1", "ld-musl-aarch64.so.1"):
            if bad_musl in needed_set:
                errors.append(f"Cross-libc contamination in glibc build: {bad_musl}")
    elif variant == "musl":
        if not ({"libc.musl-aarch64.so.1", "ld-musl-aarch64.so.1"} & needed_set):
            errors.append(
                "Missing required musl DT_NEEDED library: "
                "expected libc.musl-aarch64.so.1 or ld-musl-aarch64.so.1"
            )
        if "libc.so.6" in needed_set:
            errors.append("Cross-libc contamination in musl build: libc.so.6")
    else:
        errors.append(f"Unsupported variant: {variant}")

    for lib in needed:
        if lib in FORBIDDEN_EXACT_NEEDED:
            errors.append(f"Forbidden DT_NEEDED library present: {lib}")
        elif lib.startswith("libLLVM"):
            errors.append(f"Forbidden LLVM DT_NEEDED library present: {lib}")

    return errors


def verify_elf(
    so_path: pathlib.Path,
    variant: str,
    readelf_bin: str | None = None,
    nm_bin: str | None = None,
) -> None:
    if not so_path.is_file():
        raise RuntimeError(f"Target shared library not found: {so_path}")

    failures: list[str] = []

    # 1 & 2 (Pure Python): ELF64 LE ET_DYN EM_AARCH64 + 16KB PT_LOAD alignment/congruence
    hdr, py_loads = parse_elf64_le_headers_pure_python(so_path)
    if hdr["e_type"] != ET_DYN:
        failures.append(f"Expected ET_DYN ({ET_DYN}), got e_type={hdr['e_type']}")
    if hdr["e_machine"] != EM_AARCH64:
        failures.append(f"Expected EM_AARCH64 ({EM_AARCH64}), got e_machine={hdr['e_machine']}")
    if not py_loads:
        failures.append("No PT_LOAD segments found in ELF binary")
    for idx, (p_offset, p_vaddr, p_align) in enumerate(py_loads):
        if p_align < PAGE_SIZE_16K or (p_align % PAGE_SIZE_16K) != 0:
            failures.append(
                f"PT_LOAD[{idx}] alignment 0x{p_align:x} violates 16KB requirement (>= 0x4000 & multiple of 0x4000)"
            )
        if (p_offset % PAGE_SIZE_16K) != (p_vaddr % PAGE_SIZE_16K):
            failures.append(
                f"PT_LOAD[{idx}] offset 0x{p_offset:x} and vaddr 0x{p_vaddr:x} are not congruent mod 16KB"
            )

    # Resolve readelf / nm
    resolved_readelf = readelf_bin or shutil.which("readelf") or shutil.which("llvm-readelf")
    if not resolved_readelf:
        raise RuntimeError("Neither readelf nor llvm-readelf found in PATH")

    # Cross-check readelf -h & readelf -lW
    h_out = run_tool([resolved_readelf, "-h", str(so_path)])
    h_info = parse_readelf_header(h_out)
    if "ELF64" not in h_info.get("Class", ""):
        failures.append(f"readelf -h Class mismatch: {h_info.get('Class', '<missing>')}")
    if "little endian" not in h_info.get("Data", "").lower():
        failures.append(f"readelf -h Data mismatch: {h_info.get('Data', '<missing>')}")
    if "DYN" not in h_info.get("Type", ""):
        failures.append(f"readelf -h Type mismatch: {h_info.get('Type', '<missing>')}")
    if "AArch64" not in h_info.get("Machine", ""):
        failures.append(f"readelf -h Machine mismatch: {h_info.get('Machine', '<missing>')}")

    l_out = run_tool([resolved_readelf, "-lW", str(so_path)])
    re_loads = parse_readelf_loads(l_out)
    if len(re_loads) != len(py_loads):
        failures.append(f"PT_LOAD count mismatch between pure-Python ({len(py_loads)}) and readelf ({len(re_loads)})")

    # 3 & 4: DT_NEEDED checks
    d_out = run_tool([resolved_readelf, "-dW", str(so_path)])
    needed = parse_readelf_needed(d_out)
    failures.extend(check_needed(needed, variant))

    # 5: GLIBC max version requirement check
    max_glibc_str = "n/a (musl)"
    if variant == "glibc":
        v_out = run_tool([resolved_readelf, "-VW", str(so_path)])
        glibc_vers, cxx_vers = parse_version_needs(v_out)
        failures.extend(check_glibc_version_ceiling(glibc_vers))
        if cxx_vers:
            failures.append(f"Forbidden C++ symbol version needs present: {', '.join(sorted(set(cxx_vers)))}")
        if glibc_vers:
            highest = max(glibc_vers, key=lambda item: item[1])
            max_glibc_str = highest[0]

    # 6: Dynamic defined exports
    resolved_nm = nm_bin or shutil.which("nm") or shutil.which("llvm-nm")
    if resolved_nm:
        nm_out = run_tool([resolved_nm, "-D", "--defined-only", str(so_path)])
        exports = parse_nm_defined_exports(nm_out)
    else:
        ds_out = run_tool([resolved_readelf, "--dyn-syms", "-W", str(so_path)])
        exports = parse_readelf_dynsym_defined_exports(ds_out)
    failures.extend(check_exports(exports))

    print(f"=== Turnip ELF Gate Summary ({variant}): {so_path} ===")
    print(f"  ELF      : ELF64 LE ET_DYN EM_AARCH64 | PT_LOADs={len(py_loads)} (all 16KB aligned & congruent)")
    print(f"  DT_NEEDED: {', '.join(needed) if needed else '<none>'}")
    print(f"  Max GLIBC: {max_glibc_str}")
    print(f"  Exports  : {len(exports)} defined dynamic symbol(s): {', '.join(sorted(set(exports))[:12])}")

    if failures:
        print("FAILURES:", file=sys.stderr)
        for msg in failures:
            print(f"  - {msg}", file=sys.stderr)
        raise SystemExit(1)

    print(f">>> [PASS] Turnip ELF & ABI gate passed for {variant} ({so_path.name})")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Verify AegisBox Turnip KGSL Vulkan ICD ELF/ABI invariants.")
    parser.add_argument("--variant", required=True, choices=("glibc", "musl"), help="Target C library variant.")
    parser.add_argument("--readelf", default=None, help="Explicit path to readelf / llvm-readelf.")
    parser.add_argument("--nm", default=None, help="Explicit path to nm / llvm-nm.")
    parser.add_argument("so_path", type=pathlib.Path, help="Path to libvulkan_freedreno.so.")
    args = parser.parse_args(argv[1:])

    verify_elf(args.so_path, args.variant, readelf_bin=args.readelf, nm_bin=args.nm)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main(sys.argv))
    except (RuntimeError, ValueError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
