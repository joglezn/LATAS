#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Quality check of the three compiled SDXL UNet parts on the x86 HTP simulator.

Runs part1.bin -> part2.bin -> part3.bin with qnn-net-run (one invocation per part for all samples, so each
context loads once), feeding every part's dequantized float outputs to the next part by tensor name, as the
engine will, and compares part 3's noise_pred with the fp32 reference (NNN_ref.raw): cosine, relative error
||q - ref|| / ||ref||, max abs error. Samples come from make_calibration_sdxl.py (part1_list.txt).

    source env.sh ~/qairt ~/qenv
    python3 compare_sdxl_chain.py work/sdxl/out work/sdxl/heldout --samples 0,3,4,7
"""
import argparse, glob, os, re, subprocess, sys, time
import numpy as np

P_IN = {1: ["latent", "timestep", "text_emb", "text_embeds", "time_ids"],
        2: ["h1", "emb", "text_emb", "r8"],
        3: ["h2", "emb", "text_emb", "r7", "r6", "r5", "r4", "r3", "r2", "r1", "r0"]}


def parse(line):
    return dict(m.groups() for m in re.finditer(r"(\w+):=(\S+)", line))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("bins", help="folder with part1.bin part2.bin part3.bin")
    ap.add_argument("calib", help="folder written by make_calibration_sdxl.py")
    ap.add_argument("--samples", required=True, help="comma-separated call numbers")
    ap.add_argument("--work", default=None)
    a = ap.parse_args()
    qairt = os.environ.get("QAIRT_DIR") or sys.exit("source env.sh first")
    pick = [int(s) for s in a.samples.split(",")]
    first = [l for l in open(os.path.join(a.calib, "part1_list.txt")).read().splitlines() if l.strip()]
    work = a.work or os.path.join(a.calib, "chain_out")
    cur = [parse(first[k]) for k in pick]          # tensor name -> file, per sample
    for p in (1, 2, 3):
        d = os.path.join(work, f"part{p}")
        os.makedirs(d, exist_ok=True)
        lst = os.path.join(d, "input_list.txt")
        open(lst, "w").write("\n".join(" ".join(f"{n}:={t[n]}" for n in P_IN[p]) for t in cur) + "\n")
        t0 = time.time()
        subprocess.run([os.path.join(qairt, "bin/x86_64-linux-clang/qnn-net-run"),
                        "--backend", os.path.join(qairt, "lib/x86_64-linux-clang/libQnnHtp.so"),
                        "--retrieve_context", os.path.join(a.bins, f"part{p}.bin"),
                        "--input_list", lst, "--output_dir", d], check=True, stdout=subprocess.DEVNULL)
        print(f"part {p}: {time.time() - t0:.0f} s for {len(pick)} samples", flush=True)
        for i, t in enumerate(cur):                # outputs join the tensors available to the next part
            for f in glob.glob(os.path.join(d, f"Result_{i}", "*.raw")):
                t[os.path.basename(f)[:-4]] = f
    print(f"\n{'call':>4} {'timestep':>8} {'cosine':>8} {'rel err':>8} {'max abs':>8}")
    cos_all, rel_all = [], []
    for i, k in enumerate(pick):
        base = os.path.join(a.calib, f"{k:03d}_")
        ref = np.fromfile(base + "ref.raw", np.float32)
        q = np.fromfile(cur[i]["noise_pred"], np.float32)
        t = float(np.fromfile(base + "timestep.raw", np.float32)[0])
        cos = float(q @ ref / (np.linalg.norm(q) * np.linalg.norm(ref) + 1e-12))
        rel = float(np.linalg.norm(q - ref) / (np.linalg.norm(ref) + 1e-12))
        cos_all.append(cos); rel_all.append(rel)
        print(f"{k:>4} {t:>8.1f} {cos:>8.5f} {rel:>8.4f} {np.abs(q - ref).max():>8.4f}")
    print(f"\nmean cosine {np.mean(cos_all):.5f}, worst {np.min(cos_all):.5f}; mean rel err {np.mean(rel_all):.4f}")


if __name__ == "__main__":
    main()
