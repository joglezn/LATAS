#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Finds the llama.cpp builds whose ggml equals the one LATAS carries, so the app (or Gradle) can download the Hexagon
plugin that llama.cpp publishes for exactly that ggml. See docs/plan-hexagon-plugin.md.

  tools/pin_hexagon_plugin.py --around 12345                 # search near build 12345, write the range
  tools/pin_hexagon_plugin.py --check                         # offline: is the range file still valid for this ggml tree?

What is compared (byte for byte, against the same path in each llama.cpp tag): the public ggml headers, ggml-backend-impl.h,
ggml-impl.h and everything under ggml/src/ggml-hexagon (host side and NPU kernels), except the files in --ignore
(LATAS patches CMakeLists.txt). A tag counts only if it also has the Snapdragon package among its release assets.
Output (app/src/main/assets/hexagon-plugin.json): the contiguous run of matching builds, and a fingerprint of the compared files.
Needs network for the search; only the standard library. Set SSL_CERT_FILE if your network needs a custom CA bundle.
"""
import argparse
import concurrent.futures as cf
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

REPO = "https://github.com/ggml-org/llama.cpp"
RAW = "https://raw.githubusercontent.com/ggml-org/llama.cpp/{tag}/{path}"
ASSET = "https://github.com/ggml-org/llama.cpp/releases/download/{tag}/llama-{tag}-bin-android-arm64-snapdragon.tar.gz"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_TREE = os.path.join(ROOT, "app/src/main/cpp/llama.cpp-b12611")
DEFAULT_OUT = os.path.join(ROOT, "app/src/main/assets/hexagon-plugin.json")
# Checked first on every candidate (cheap), then the whole list for the ones that pass.
KEY_FILES = [
    "ggml/include/ggml.h", "ggml/include/ggml-backend.h", "ggml/src/ggml-backend-impl.h",
    "ggml/src/ggml-hexagon/ggml-hexagon.cpp", "ggml/src/ggml-hexagon/htp-common.h",
    "ggml/src/ggml-hexagon/htp/main.c", "ggml/src/ggml-hexagon/htp/matmul-ops.c",
]


def sha256_bytes(b):
    return hashlib.sha256(b).hexdigest()


def compared_files(tree, ignore):
    """Relative paths of the files of the LATAS ggml tree that must equal the llama.cpp ones."""
    out = []
    inc = os.path.join(tree, "ggml/include")
    for name in sorted(os.listdir(inc)):
        if name.endswith(".h"):
            out.append("ggml/include/" + name)
    for p in ("ggml/src/ggml-backend-impl.h", "ggml/src/ggml-impl.h"):
        if os.path.exists(os.path.join(tree, p)):
            out.append(p)
    hexdir = os.path.join(tree, "ggml/src/ggml-hexagon")
    for dp, _, files in os.walk(hexdir):
        for f in sorted(files):
            if f in ignore:
                continue
            out.append(os.path.relpath(os.path.join(dp, f), tree).replace(os.sep, "/"))
    return sorted(set(out))


def local_hashes(tree, files):
    h = {}
    for p in files:
        with open(os.path.join(tree, p), "rb") as f:
            # git autocrlf on Windows checks out CRLF; upstream and the recorded fingerprint are LF
            h[p] = sha256_bytes(f.read().replace(b"\r\n", b"\n"))
    return h


def fingerprint(hashes):
    return sha256_bytes("\n".join(f"{p} {h}" for p, h in sorted(hashes.items())).encode())


def fetch(url, retries=3):
    for i in range(retries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "latas-pin"}), timeout=40) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return None
            time.sleep(1 + i)
        except Exception:
            time.sleep(1 + i)
    return None


def has_asset(tag):
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None
    op = urllib.request.build_opener(NoRedirect)
    try:
        r = op.open(urllib.request.Request(ASSET.format(tag=tag), method="HEAD", headers={"User-Agent": "latas-pin"}), timeout=40)
        return 200 <= r.status < 400
    except urllib.error.HTTPError as e:
        return 300 <= e.code < 400
    except Exception:
        return False


def list_tags():
    out = subprocess.run(["git", "ls-remote", "--tags", REPO], capture_output=True, text=True, timeout=180).stdout
    tags = sorted({int(m.group(1)) for m in re.finditer(r"refs/tags/b(\d+)$", out, re.M)})
    return tags


def matches(tag, paths, local, pool):
    def one(p):
        data = fetch(RAW.format(tag=f"b{tag}", path=p))
        return p, (sha256_bytes(data) if data is not None else None)
    bad = []
    for p, h in pool.map(one, paths):
        if h != local[p]:
            bad.append(p)
    return bad


def search(args):
    tree = args.tree
    files = compared_files(tree, set(args.ignore))
    local = local_hashes(tree, files)
    fp = fingerprint(local)
    key = [p for p in KEY_FILES if p in local]
    tags = [t for t in list_tags() if abs(t - args.around) <= args.span]
    print(f"{len(files)} files compared, fingerprint {fp[:16]}…; {len(tags)} tags in b{args.around - args.span}..b{args.around + args.span}", file=sys.stderr)
    full = []      # (tag, has_asset)
    near = []      # (tag, differing files) of the closest misses
    with cf.ThreadPoolExecutor(8) as pool:
        for t in tags:
            bad_key = matches(t, key, local, pool)
            if bad_key:
                continue
            bad = matches(t, [p for p in files if p not in key], local, pool)
            asset = has_asset(f"b{t}")
            print(f"  b{t}: {'MATCH' if not bad else 'differs in ' + str(len(bad)) + ' files'}; package {'yes' if asset else 'no'}", file=sys.stderr)
            if not bad:
                full.append((t, asset))
            else:
                near.append((t, bad))
    good = [t for t, a in full if a]
    if not good:
        print("No build with the same ggml AND the Snapdragon package in that window.", file=sys.stderr)
        for t, bad in near[:5]:
            print(f"  closest: b{t}, differs in {bad[:6]}", file=sys.stderr)
        return 1
    # The run of matching builds around the newest one: every tag in between that has a package must match too.
    existing = [t for t in tags]
    good_set = set(good)
    hi = max(good)
    lo = hi
    for t in sorted([t for t in existing if t <= hi], reverse=True):
        if t in good_set:
            lo = t
        elif t < hi and has_asset(f"b{t}") and t not in {x for x, _ in full}:
            break
    result = {"minBuild": lo, "maxBuild": hi, "matching": sorted(good_set & set(range(lo, hi + 1))),
              "fingerprint": fp, "files": len(files)}
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(result, f, indent=2)
        f.write("\n")
    print(json.dumps(result))
    return 0


def check(args):
    """Offline: the range file still describes the ggml tree that is in the repository."""
    if not os.path.exists(args.out):
        print(f"{args.out} is missing: run tools/pin_hexagon_plugin.py --around <build>", file=sys.stderr)
        return 1
    files = compared_files(args.tree, set(args.ignore))
    fp = fingerprint(local_hashes(args.tree, files))
    want = json.load(open(args.out, encoding="utf-8")).get("fingerprint")
    if fp != want:
        print("ggml (or its Hexagon backend) changed since hexagon-plugin.json was made: run tools/pin_hexagon_plugin.py --around <build>",
              file=sys.stderr)
        return 1
    print("hexagon-plugin.json matches this ggml tree")
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--tree", default=DEFAULT_TREE, help="LATAS's llama.cpp tree")
    ap.add_argument("--out", default=DEFAULT_OUT)
    ap.add_argument("--around", type=int, default=12345, help="build number to search around")
    ap.add_argument("--span", type=int, default=120)
    ap.add_argument("--ignore", nargs="*", default=["CMakeLists.txt"], help="file names that LATAS patches")
    ap.add_argument("--check", action="store_true", help="offline: verify the range file against the tree")
    a = ap.parse_args()
    sys.exit(check(a) if a.check else search(a))


if __name__ == "__main__":
    main()
