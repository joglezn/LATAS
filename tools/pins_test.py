#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Static checks of the security and release rules that a PR must not break (no Android, no network).
Run:  python3 -I tools/pins_test.py        (exit code 1 on the first group of failures)

  - the Hexagon plugin is only installed against a known SHA-256 (NpuKernels.kt), for the builds listed in assets/hexagon-plugin.json
  - the NPU files hosted by jaygensi on Hugging Face point to a fixed commit, never to `main`
  - the Telegram token is never written to the preferences without encryption (TokenStore.kt)
  - the manifest keeps backup off and exports only the launcher activity
  - versionName is the newest section of CHANGELOG.md and the tag-style numbers agree (the beta.7 mistake)
"""
import json, os, re, sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
J = os.path.join(ROOT, "app/src/main/java/com/localai/latas")


def read(*p):
    with open(os.path.join(ROOT, *p), encoding="utf-8") as f:
        return f.read()


failures = []


def check(cond, msg):
    if not cond:
        failures.append(msg)


# --- Hexagon plugin hashes
npu = read(J, "llama/NpuKernels.kt")
known = {int(k): v for k, v in re.findall(r"(\d{5})\s+to\s+\"([0-9a-f]+)\"", npu)}
meta = json.loads(read("app/src/main/assets/hexagon-plugin.json"))
check(known, "NpuKernels.kt: KNOWN_SHA256 is empty or not found")
check(all(re.fullmatch(r"[0-9a-f]{64}", h) for h in known.values()), "KNOWN_SHA256: every value must be 64 lower-case hex digits")
check(len(set(known.values())) == len(known), "KNOWN_SHA256: two builds share a hash")
check(sorted(known) == sorted(meta["matching"]), f"KNOWN_SHA256 builds {sorted(known)} differ from hexagon-plugin.json 'matching' {meta['matching']}")
cmin = int(re.search(r"COMPAT_MIN\s*=\s*(\d+)", npu).group(1)); cmax = int(re.search(r"COMPAT_MAX\s*=\s*(\d+)", npu).group(1))
check((cmin, cmax) == (meta["minBuild"], meta["maxBuild"]), "COMPAT_MIN/MAX differ from hexagon-plugin.json")
check(all(cmin <= n <= cmax for n in known), "KNOWN_SHA256 has a build outside COMPAT_MIN..COMPAT_MAX")
check("expected != null" not in npu and "none (not checked)" not in npu, "NpuKernels.kt: the package hash check must not be optional")
check("if (actual != expected)" in npu, "NpuKernels.kt: the hash of the download must be compared with the expected one")

# --- Hugging Face pins
img = read(J, "image/ImageModelManager.kt")
for m in re.finditer(r"huggingface\.co/jaygensi/[^\"\s]+", img):
    u = m.group(0)
    check(re.search(r"/resolve/[0-9a-f]{40}/", u) is not None, f"unpinned jaygensi download (use a 40-hex commit, not main): {u}")

# --- the embeddings model of the semantic search (downloaded from Hugging Face)
emb = read(J, "knowledge/Embedder.kt")
commit = re.search(r'COMMIT\s*=\s*"([0-9a-f]+)"', emb); sha = re.search(r'SHA256\s*=\s*"([0-9a-f]+)"', emb)
check(commit and re.fullmatch(r"[0-9a-f]{40}", commit.group(1)), "Embedder.kt: COMMIT must be a 40-hex commit, not a branch name")
check(sha and re.fullmatch(r"[0-9a-f]{64}", sha.group(1)), "Embedder.kt: SHA256 must be 64 lower-case hex digits")
check("/resolve/$COMMIT/" in emb, "Embedder.kt: the download URL must use the pinned commit")
check("Integrity.sha256(part) != SHA256" in emb, "Embedder.kt: the downloaded file must be compared with the pinned SHA-256")

# --- token storage
ts = read(J, "TokenStore.kt")
save = ts[ts.index("fun save("):ts.index("private fun key()")]
check("PREF_PLAIN" not in re.sub(r"\.remove\(PREF_PLAIN\)", "", save), "TokenStore.save writes the token in plain text")
check("fun save(prefs: SharedPreferences, token: String): Boolean" in ts, "TokenStore.save must report whether it was stored")

# --- manifest
man = read("app/src/main/AndroidManifest.xml")
check('android:allowBackup="false"' in man, "manifest: allowBackup must be false")
exported = re.findall(r'<(activity|service|receiver|provider)\s+android:name="([^"]+)"[^>]*?android:exported="true"', man, re.S)
check(exported == [("activity", ".MainActivity")], f"manifest: only MainActivity may be exported, found {exported}")
check("usesCleartextTraffic=\"true\"" not in man, "manifest: cleartext traffic must stay off")

# --- versions
gradle = read("app/build.gradle.kts")
vname = re.search(r'versionName = "([^"]+)"', gradle).group(1)
vcode = int(re.search(r"versionCode = (\d+)", gradle).group(1))
sections = re.findall(r"^## (\S+)", read("CHANGELOG.md"), re.M)
released = [s for s in sections if s != "Unreleased"]
check(released and released[0] == vname, f"CHANGELOG.md: newest section {released[:1]} must equal versionName {vname}")
check(vcode >= 12, f"versionCode {vcode} must be at least 12 (beta.7 was tagged with 11 by mistake)")

if failures:
    print("FAILED:")
    for f in failures:
        print("  -", f)
    sys.exit(1)
print(f"pins_test OK ({len(known)} plugin hashes, {len(re.findall('jaygensi/', img))} pinned URLs, version {vname}/{vcode})")
