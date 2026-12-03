#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Quality of the compiled SDXL VAE decoder on the x86 HTP simulator: decoded 768 px images against the fp32 decode
(eval/ of export_sdxl_vae.py). PSNR (dB, images in [0, 1]), mean and max absolute error on the 0..255 scale.

    source env.sh ~/qairt ~/qenv
    python3 compare_sdxl_vae.py work/sdxl/vae_out/vae.bin work/sdxl/vae/eval --samples 0,3,7
"""
import argparse, glob, os, subprocess, sys, time
import numpy as np


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("binary"); ap.add_argument("folder"); ap.add_argument("--samples", required=True)
    ap.add_argument("--out", help="qnn-net-run output folder (default: <folder>/qnn_out)")
    a = ap.parse_args()
    qairt = os.environ.get("QAIRT_DIR") or sys.exit("source env.sh first")
    lines = [l for l in open(os.path.join(a.folder, "input_list.txt")).read().splitlines() if l.strip()]
    pick = [int(s) for s in a.samples.split(",")]
    out = a.out or os.path.join(a.folder, "qnn_out")
    os.makedirs(out, exist_ok=True)
    sub = os.path.join(out, "input_list.txt")
    open(sub, "w").write("\n".join(lines[k] for k in pick) + "\n")
    t0 = time.time()
    subprocess.run([os.path.join(qairt, "bin/x86_64-linux-clang/qnn-net-run"),
                    "--backend", os.path.join(qairt, "lib/x86_64-linux-clang/libQnnHtp.so"),
                    "--retrieve_context", a.binary, "--input_list", sub, "--output_dir", out],
                   check=True, stdout=subprocess.DEVNULL)
    print(f"qnn-net-run: {time.time() - t0:.0f} s for {len(pick)} images")
    print(f"{'image':>5} {'PSNR dB':>8} {'mean err':>9} {'max err':>8}   (0..255 scale)")
    ps = []
    for r, k in enumerate(pick):
        ref = np.fromfile(os.path.join(a.folder, f"{k:03d}_ref.raw"), np.float32)
        q = np.fromfile(glob.glob(os.path.join(out, f"Result_{r}", "*.raw"))[0], np.float32)
        mse = float(((q - ref) ** 2).mean())
        psnr = 10 * np.log10(1 / max(mse, 1e-12))
        ps.append(psnr)
        print(f"{k:>5} {psnr:>8.1f} {np.abs(q - ref).mean() * 255:>9.2f} {np.abs(q - ref).max() * 255:>8.1f}")
    print(f"\nmean PSNR {np.mean(ps):.1f} dB")


if __name__ == "__main__":
    main()
