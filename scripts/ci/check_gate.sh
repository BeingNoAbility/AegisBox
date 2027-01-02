#!/usr/bin/env bash
# Linux/macOS port of AegisBox's Three Non-Negotiable Red-Line, Design-System, and Per-File LOC Gate.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WITH_MERGED=0
if [[ "${1:-}" == "--with-merged-manifests" ]]; then
  WITH_MERGED=1
fi

PYTHON_BIN="python3"
if ! "$PYTHON_BIN" -c "import sys" >/dev/null 2>&1; then
  PYTHON_BIN="python"
fi

"$PYTHON_BIN" - "$ROOT" "$WITH_MERGED" <<'PYEOF'
import os, re, sys
import xml.etree.ElementTree as ET

root = sys.argv[1]
with_merged = sys.argv[2] == "1"
failures = []

# 1. Manifest Red-Line Checks (zero forbidden storage perms + allowBackup="false")
android_ns = "{http://schemas.android.com/apk/res/android}"
manifests = [os.path.join(root, "android", "app", "src", "main", "AndroidManifest.xml")]
if with_merged:
    merged_base = os.path.join(root, "android", "app", "build", "intermediates", "merged_manifests")
    if os.path.isdir(merged_base):
        for dirpath, _, filenames in os.walk(merged_base):
            for fn in filenames:
                if fn == "AndroidManifest.xml":
                    manifests.append(os.path.join(dirpath, fn))

for mpath in manifests:
    tree = ET.parse(mpath)
    mroot = tree.getroot()
    declared_perms = set()
    for perm_el in mroot.findall(".//uses-permission"):
        pname = perm_el.attrib.get(f"{android_ns}name", "")
        declared_perms.add(pname)
        if re.search(r"MANAGE_EXTERNAL_STORAGE|READ_MEDIA_|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE", pname):
            failures.append(f"Red Line #2 violation: {mpath} declares forbidden permission {pname}")
    if "android.permission.REQUEST_DELETE_PACKAGES" not in declared_perms:
        failures.append(
            f"Red Line #3 violation: {mpath} missing android.permission.REQUEST_DELETE_PACKAGES (required for ACTION_DELETE uninstall prompt on API 28+)"
        )
    app_el = mroot.find("application")
    if app_el is None or app_el.attrib.get(f"{android_ns}allowBackup") != "false":
        failures.append(f'Red Line #3 violation: {mpath} missing android:allowBackup="false"')

# 1b. R8 / ProGuard JNI Callback Preservation Gate (prevents v1.0.0 DisplaySessionCallback stripping regression)
proguard_path = os.path.join(root, "android", "app", "proguard-rules.pro")
if not os.path.isfile(proguard_path):
    failures.append("Missing android/app/proguard-rules.pro")
else:
    pg_txt = open(proguard_path, "r", encoding="utf-8").read()
    for required_rule in (
        "-keep interface io.github.beingnoability.aegisbox.core.DisplaySessionCallback",
        "-keep class * implements io.github.beingnoability.aegisbox.core.DisplaySessionCallback",
    ):
        if required_rule not in pg_txt:
            failures.append(f"R8 gate: proguard-rules.pro missing required JNI callback rule: {required_rule}")

mapping_root = os.path.join(root, "android", "app", "build", "outputs", "mapping")
if with_merged and os.path.isdir(mapping_root):
    for variant in sorted(os.listdir(mapping_root)):
        vdir = os.path.join(mapping_root, variant)
        usage_p = os.path.join(vdir, "usage.txt")
        map_p = os.path.join(vdir, "mapping.txt")
        if os.path.isfile(usage_p):
            in_cb = False
            with open(usage_p, "r", encoding="utf-8", errors="replace") as fh:
                for line in fh:
                    if not line.startswith(" "):
                        in_cb = (
                            "DisplaySessionCallback" in line
                            or "DesktopSessionController$attachDesktopSurfaceLocked$cb" in line
                        )
                    elif in_cb and re.search(r"\b(onGpuStatus|onFrameStats|onError|onRemoteClipboardChanged|onRemoteCursorPos|onExternalInputReleased)\(", line):
                        failures.append(f"R8 gate ({variant}): JNI callback method stripped in usage.txt: {line.strip()}")
        if os.path.isfile(map_p):
            cb_methods_seen = set()
            impl_methods_seen = set()
            cur_cls = ""
            with open(map_p, "r", encoding="utf-8", errors="replace") as fh:
                for line in fh:
                    if not line.startswith(" ") and " -> " in line:
                        cur_cls = line.split(" -> ", 1)[0].strip()
                    elif line.startswith("    "):
                        m = re.search(r"\b(onGpuStatus|onFrameStats|onError|onRemoteClipboardChanged|onRemoteCursorPos|onExternalInputReleased)\([^)]*\)(?::[0-9:]+)?\s*->\s*(\S+)", line)
                        if m and (
                            cur_cls == "io.github.beingnoability.aegisbox.core.DisplaySessionCallback"
                            or cur_cls.startswith("io.github.beingnoability.aegisbox.ui.DesktopSessionController$")
                        ):
                            orig_m, mapped_m = m.group(1), m.group(2)
                            if mapped_m != orig_m:
                                failures.append(f"R8 gate ({variant}): {cur_cls}.{orig_m} was renamed to {mapped_m}")
                            if cur_cls == "io.github.beingnoability.aegisbox.core.DisplaySessionCallback":
                                cb_methods_seen.add(orig_m)
                            else:
                                impl_methods_seen.add(orig_m)
            for req in ("onGpuStatus", "onFrameStats", "onError", "onRemoteClipboardChanged", "onRemoteCursorPos", "onExternalInputReleased"):
                if req not in impl_methods_seen:
                    failures.append(f"R8 gate ({variant}): DisplaySessionCallback implementor missing preserved method {req} in mapping.txt")

# 2. Static Red-Line, Dead Self-Compat & Design-System Checks
def walk_sources(base_dirs, exts, exclude_parts=()):
    out = []
    for base in base_dirs:
        if not os.path.isdir(base):
            continue
        for dirpath, dirnames, filenames in os.walk(base):
            dirnames[:] = [d for d in dirnames if d not in ("target", "build", ".gradle", ".cxx")]
            if any(ex in dirpath.replace("\\", "/").split("/") for ex in exclude_parts):
                continue
            for fn in filenames:
                if os.path.splitext(fn)[1] in exts:
                    out.append(os.path.join(dirpath, fn))
    return sorted(out, key=lambda p: os.path.relpath(p, root).replace("\\", "/"))

prod_files = walk_sources(
    [os.path.join(root, "runtime"), os.path.join(root, "android", "app", "src", "main")],
    {".rs", ".kt", ".c", ".cpp", ".h"},
    exclude_parts=("aegis-redteam",),
)

banned_patterns = [
    (re.compile(r"/data/adb/modules"), "Red Line #1 (/data/adb/modules)"),
    (re.compile(r"sepolicy\.rule"), "Red Line #1 (sepolicy.rule)"),
    (re.compile(r"post-fs-data\.sh|boot-completed\.d"), "Red Line #1 (KernelSU boot script)"),
    (
        re.compile(r"\b(is_oci_uid_block_tun_safe|enable_gpu_passthrough|enable_systemd|updateInstanceSystemd|XvfbMmapSource|ensureAlpineMiniRootfs|socks5ProxyUrl)\b"),
        "Removed pre-release self-compat symbol",
    ),
]

comment_re = re.compile(r"^\s*(//|/\*|\*)")
for fpath in prod_files:
    rel = os.path.relpath(fpath, root).replace("\\", "/")
    with open(fpath, "r", encoding="utf-8", errors="replace") as fh:
        for lineno, line in enumerate(fh, 1):
            if comment_re.match(line):
                continue
            for pat, label in banned_patterns:
                if pat.search(line):
                    failures.append(f"{label} hit in {rel}:{lineno}: {line.strip()}")

kt_main = walk_sources([os.path.join(root, "android", "app", "src", "main", "kotlin")], {".kt"})
legacy_color_re = re.compile(r"\bAegisColors\.")
raw_color_re = re.compile(r"\bColor\(0x")
for fpath in kt_main:
    rel = os.path.relpath(fpath, root).replace("\\", "/")
    is_theme = "/ui/theme/" in rel or os.path.basename(fpath) == "TermlibTerminalPane.kt"
    with open(fpath, "r", encoding="utf-8", errors="replace") as fh:
        for lineno, line in enumerate(fh, 1):
            if comment_re.match(line):
                continue
            if legacy_color_re.search(line):
                failures.append(f"Design-system violation (legacy AegisColors.) in {rel}:{lineno}: {line.strip()}")
            if not is_theme and raw_color_re.search(line):
                failures.append(f"Design-system violation (raw Color(0x...) outside ui/theme) in {rel}:{lineno}: {line.strip()}")

# 2b. Clippy too_many_arguments Ratchet across runtime/**/*.rs (ceiling: 12)
TOO_MANY_ARGS_MAX = 12
too_many_args_re = re.compile(r"clippy::too_many_arguments")
runtime_rs_files = walk_sources([os.path.join(root, "runtime")], {".rs"})
too_many_args_hits = []
for fpath in runtime_rs_files:
    rel = os.path.relpath(fpath, root).replace("\\", "/")
    with open(fpath, "r", encoding="utf-8", errors="replace") as fh:
        for lineno, line in enumerate(fh, 1):
            if comment_re.match(line):
                continue
            matches = too_many_args_re.findall(line)
            for _ in matches:
                too_many_args_hits.append(f"{rel}:{lineno}: {line.strip()}")

too_many_args_count = len(too_many_args_hits)
if too_many_args_count > TOO_MANY_ARGS_MAX:
    details = "\n".join(f"      {h}" for h in too_many_args_hits)
    failures.append(
        f"Clippy ratchet fail: clippy::too_many_arguments count {too_many_args_count} > ceiling {TOO_MANY_ARGS_MAX} in runtime/:\n{details}"
    )

# 3. Per-File LOC Hard Limits (matching scripts/check_gate.ps1)
cfg_test_re = re.compile(r"^(\s*)#\[cfg\(test\)\]\s*$")
mod_block_re = re.compile(r"^(\s*)(?:pub(?:\([^)]*\))?\s+)?mod\s+[A-Za-z_][A-Za-z0-9_]*\s*\{")

def count_rust_prod_lines(lines):
    """Count lines in a production Rust file, excluding inline `#[cfg(test)] mod ... { ... }` blocks."""
    total = len(lines)
    prod = 0
    i = 0
    while i < total:
        m = cfg_test_re.match(lines[i])
        if m:
            indent = m.group(1)
            mod_line = None
            for j in range(i + 1, min(i + 4, total)):
                mm = mod_block_re.match(lines[j])
                if mm and mm.group(1) == indent:
                    mod_line = j
                    break
                stripped = lines[j].strip()
                if stripped and not stripped.startswith("#[") and not stripped.startswith("//"):
                    break
            if mod_line is not None:
                if lines[mod_line].rstrip().endswith("}"):
                    i = mod_line + 1
                    continue
                close_re = re.compile(r"^" + re.escape(indent) + r"\}\s*$")
                k = mod_line + 1
                while k < total and not close_re.match(lines[k]):
                    k += 1
                i = k + 1 if k < total else total
                continue
        prod += 1
        i += 1
    return prod

def is_rust_test_file(rel, name, ext):
    return (
        rel.startswith("runtime/aegis-redteam/")
        or (
            rel.startswith("runtime/")
            and ext == ".rs"
            and (
                name == "tests.rs"
                or name.endswith("_tests.rs")
                or name.endswith("_test.rs")
                or "/tests/" in rel
            )
        )
    )

all_src = walk_sources(
    [os.path.join(root, "runtime"), os.path.join(root, "android", "app", "src")],
    {".rs", ".kt", ".c", ".cpp", ".h"},
)
soft_warns = 0
hard_fails = 0
for fpath in all_src:
    rel = os.path.relpath(fpath, root).replace("\\", "/")
    ext = os.path.splitext(fpath)[1]
    name = os.path.basename(fpath)
    with open(fpath, "r", encoding="utf-8", errors="replace") as fh:
        raw_lines = [line.rstrip("\r\n") for line in fh]
    total_lines = len(raw_lines)
    if (
        is_rust_test_file(rel, name, ext)
        or rel.startswith("android/app/src/test/")
        or rel.startswith("android/app/src/androidTest/")
    ):
        cat, soft, hard = "Test", 600, 950
        lines = total_lines
    elif ext == ".rs":
        cat, soft, hard = "Rust", 600, 900
        lines = count_rust_prod_lines(raw_lines)
    elif ext in (".c", ".cpp", ".h"):
        cat, soft, hard = "C/C++", 600, 1000
        lines = total_lines
    elif "/ui/" in rel and not re.search(r"ViewModel|Controller|State|Coordinator", name):
        cat, soft, hard = "ComposeUI", 400, 600
        lines = total_lines
    else:
        cat, soft, hard = "KotlinCore", 500, 800
        lines = total_lines

    if lines > hard:
        hard_fails += 1
        failures.append(f"LOC HARD FAIL [{cat} {lines} > {hard}]: {rel}")
    elif lines > soft:
        soft_warns += 1

print(
    f"Checked {len(manifests)} manifest(s), {len(all_src)} source files, "
    f"& clippy::too_many_arguments ratchet ({too_many_args_count}/{TOO_MANY_ARGS_MAX}): "
    f"{hard_fails} hard LOC fail(s), {soft_warns} soft warning(s), {len(failures)} total failure(s)."
)
if failures:
    for msg in failures:
        print(f"  - {msg}", file=sys.stderr)
    raise SystemExit(1)
print("=== AEGISBOX STATIC & RED-LINE GATE PASSED (0 failures) ===")
PYEOF
