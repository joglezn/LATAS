#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Step 4 of docs/npu-finetune.md: how close a compiled, quantized model (UNet or text encoder) is to fp32.

Runs the HTP context binary (unet.bin) on the x86 HTP simulator (qnn-net-run + libQnnHtp.so, the same
library the generator uses; the CPU backend cannot run a quantized DLC) over calibration samples written by
make_calibration.py (or export_text_encoder.py --calib), and compares every output with the fp32 reference (NNN_ref.raw): cosine similarity,
relative error (||q - ref|| / ||ref||) and max abs error, with the sample's timestep (UNet).

    source env.sh ~/qairt ~/qenv
    python3 compare_quantized.py work/out/unet.bin work/calib --samples 0,8,16,24,32,40,48,56

The simulator is slow (it emulates the DSP): run a handful of samples spread over the timesteps first.
"""
import argparse, glob, os, re, subprocess, sys, time
import numpy as np


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("binary", help="unet.bin (QNN context binary)")
    ap.add_argument("calib", help="folder with NNN_latent/timestep/text_emb/ref.raw and input_list.txt")
    ap.add_argument("--samples", help="comma-separated sample numbers (default: all)")
    ap.add_argument("--out", default=None, help="qnn-net-run output folder (default: <calib>/qnn_out)")
    a = ap.parse_args()
    qairt = os.environ.get("QAIRT_DIR") or sys.exit("source env.sh first")
    lines = [l for l in open(os.path.join(a.calib, "input_list.txt")).read().splitlines() if l.strip()]
    pick = [int(s) for s in a.samples.split(",")] if a.samples else list(range(len(lines)))
    out = a.out or os.path.join(a.calib, "qnn_out")
    sub = os.path.join(out, "input_list.txt")
    os.makedirs(out, exist_ok=True)
    open(sub, "w").write("\n".join(lines[k] for k in pick) + "\n")

    t0 = time.time()
    subprocess.run([os.path.join(qairt, "bin/x86_64-linux-clang/qnn-net-run"),
                    "--backend", os.path.join(qairt, "lib/x86_64-linux-clang/libQnnHtp.so"),
                    "--retrieve_context", a.binary, "--input_list", sub, "--output_dir", out],
                   check=True, stdout=subprocess.DEVNULL)
    print(f"qnn-net-run: {time.time() - t0:.0f} s for {len(pick)} samples\n")

    print(f"{'sample':>6} {'timestep':>8} {'cosine':>8} {'rel err':>8} {'max abs':>8}")
    cos_all = []
    for r, k in enumerate(pick):
        first = re.search(r":=(\S+)", lines[k]).group(1)          # NNN_<input>.raw
        base = first[: first.rindex("_") + 1]
        ref = np.fromfile(base + "ref.raw", np.float32)
        t = float(np.fromfile(base + "timestep.raw", np.float32)[0]) if os.path.exists(base + "timestep.raw") else float("nan")
        outs = glob.glob(os.path.join(out, f"Result_{r}", "*.raw"))
        q = np.fromfile(outs[0], np.float32)
        if q.size != ref.size:
            sys.exit(f"output size {q.size} != reference {ref.size} ({outs[0]})")
        cos = float(q @ ref / (np.linalg.norm(q) * np.linalg.norm(ref) + 1e-12))
        rel = float(np.linalg.norm(q - ref) / (np.linalg.norm(ref) + 1e-12))
        cos_all.append(cos)
        print(f"{k:>6} {t:>8.1f} {cos:>8.4f} {rel:>8.4f} {np.abs(q - ref).max():>8.4f}")
    print(f"\nmean cosine {np.mean(cos_all):.4f}, worst {np.min(cos_all):.4f}")


if __name__ == "__main__":
    main()
