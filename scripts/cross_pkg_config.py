#!/usr/bin/env python3
"""Minimal deterministic cross-only pkg-config implementation for Android NDK Meson builds.
Reads ONLY directories in PKG_CONFIG_LIBDIR / PKG_CONFIG_PATH (zero host system pollution).
"""
import os
import re
import sys


def parse_version(v: str):
    parts = re.findall(r"\d+", v)
    return tuple(int(p) for p in parts) if parts else (0,)


def expand_vars(val: str, vars_map: dict) -> str:
    for _ in range(10):
        new_val = re.sub(r"\$\{([^}]+)\}", lambda m: vars_map.get(m.group(1), ""), val)
        if new_val == val:
            break
        val = new_val
    return val


def find_pc(name: str):
    dirs = []
    for env_key in ("PKG_CONFIG_LIBDIR", "PKG_CONFIG_PATH"):
        raw = os.environ.get(env_key, "")
        if raw:
            for d in raw.split(os.pathsep):
                if d and d not in dirs:
                    dirs.append(d)
    for d in dirs:
        p = os.path.join(d, f"{name}.pc")
        if os.path.isfile(p):
            return p
    return None


def load_pc(name: str):
    p = find_pc(name)
    if not p:
        return None
    vars_map = {"pcfiledir": os.path.dirname(os.path.abspath(p)).replace("\\", "/")}
    fields = {}
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            if ":" in line and ("=" not in line or line.index(":") < line.index("=")):
                k, v = line.split(":", 1)
                fields[k.strip().lower()] = expand_vars(v.strip(), vars_map)
            elif "=" in line:
                k, v = line.split("=", 1)
                vars_map[k.strip()] = expand_vars(v.strip(), vars_map)
    return vars_map, fields


def check_op(ver: str, op: str, req: str) -> bool:
    a, b = parse_version(ver), parse_version(req)
    n = max(len(a), len(b))
    a += (0,) * (n - len(a))
    b += (0,) * (n - len(b))
    if op == ">=":
        return a >= b
    if op == "<=":
        return a <= b
    if op == "=" or op == "==":
        return a == b
    if op == ">":
        return a > b
    if op == "<":
        return a < b
    return True


def main():
    args = sys.argv[1:]
    if "--version" in args:
        print("0.29.2")
        return 0

    want_cflags = False
    want_libs = False
    want_modversion = False
    want_exists = False
    want_static = False
    want_var = None
    want_list = False
    specs = []

    i = 0
    while i < len(args):
        a = args[i]
        if a in ("--cflags", "--cflags-only-I", "--cflags-only-other"):
            want_cflags = True
        elif a in ("--libs", "--libs-only-L", "--libs-only-l", "--libs-only-other"):
            want_libs = True
        elif a == "--modversion":
            want_modversion = True
        elif a == "--exists":
            want_exists = True
        elif a == "--static":
            want_static = True
        elif a.startswith("--variable="):
            want_var = a.split("=", 1)[1]
        elif a == "--variable" and i + 1 < len(args):
            i += 1
            want_var = args[i]
        elif a in ("--print-errors", "--short-errors", "--errors-to-stdout", "--silence-errors", "--keep-system-cflags", "--keep-system-libs"):
            pass
        elif a == "--list-all":
            want_list = True
        elif a.startswith("--atleast-version=") or a.startswith("--exact-version=") or a.startswith("--max-version="):
            op = ">=" if "atleast" in a else ("=" if "exact" in a else "<=")
            req = a.split("=", 1)[1]
            if specs:
                specs[-1] = (specs[-1][0], op, req)
            else:
                specs.append(("", op, req))
        elif a in (">=", "<=", "=", "==", ">", "<") and specs and i + 1 < len(args):
            specs[-1] = (specs[-1][0], a, args[i + 1])
            i += 1
        elif a.startswith("-"):
            pass
        else:
            # Handle inline "pkg >= 1.2"
            m = re.match(r"^([^\s<>=]+)\s*(>=|<=|==|=|>|<)\s*(\S+)$", a)
            if m:
                specs.append((m.group(1), m.group(2), m.group(3)))
            elif specs and specs[-1][0] == "":
                specs[-1] = (a, specs[-1][1], specs[-1][2])
            else:
                specs.append((a, None, None))
        i += 1

    if want_list:
        return 0

    if not specs:
        return 1

    cflags = []
    libs = []
    for name, op, req in specs:
        loaded = load_pc(name)
        if loaded is None:
            sys.stderr.write(f"Package {name} was not found in PKG_CONFIG_LIBDIR\n")
            return 1
        vars_map, fields = loaded
        ver = fields.get("version", "0.0.0")
        if op and req and not check_op(ver, op, req):
            sys.stderr.write(f"Package {name} ({ver}) does not satisfy {op} {req}\n")
            return 1
        if want_var is not None:
            print(vars_map.get(want_var, ""))
            return 0
        if want_modversion:
            print(ver)
            return 0
        if want_cflags:
            if fields.get("cflags"):
                cflags.append(fields["cflags"])
            if want_static and fields.get("cflags.private"):
                cflags.append(fields["cflags.private"])
        if want_libs:
            if fields.get("libs"):
                libs.append(fields["libs"])
            if want_static and fields.get("libs.private"):
                libs.append(fields["libs.private"])

    if want_exists:
        return 0
    out = []
    if want_cflags:
        out.extend(cflags)
    if want_libs:
        out.extend(libs)
    if out:
        print(" ".join(out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
